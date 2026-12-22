/*
 * Copyright 2015-2025 Real Logic Limited, Adaptive Financial Consulting Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package uk.co.real_logic.artio.engine;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.archive.client.AeronArchive;
import org.agrona.BufferUtil;
import org.agrona.CloseHelper;
import org.agrona.IoUtil;
import org.agrona.Strings;
import org.agrona.SystemUtil;
import org.agrona.Verify;
import org.agrona.collections.IntHashSet;
import org.agrona.collections.Long2ObjectCache;
import org.agrona.concurrent.AtomicBuffer;
import org.agrona.concurrent.EpochNanoClock;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.errors.ErrorConsumer;
import uk.co.real_logic.artio.CommonConfiguration;
import uk.co.real_logic.artio.ErrorHandlerFactory;
import uk.co.real_logic.artio.MonitoringAgentFactory;
import uk.co.real_logic.artio.ReproductionClock;
import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.dictionary.FixDictionary;
import uk.co.real_logic.artio.dictionary.SessionConstants;
import uk.co.real_logic.artio.engine.framer.DefaultTcpChannelSupplier;
import uk.co.real_logic.artio.engine.framer.IncrementalSessionIdGenerator;
import uk.co.real_logic.artio.engine.framer.SessionIdGenerator;
import uk.co.real_logic.artio.engine.framer.TcpChannelSupplier;
import uk.co.real_logic.artio.engine.logger.FixArchiveScanner;
import uk.co.real_logic.artio.engine.logger.ReplayIndexDescriptor;
import uk.co.real_logic.artio.fields.EpochFractionFormat;
import uk.co.real_logic.artio.fixp.FixPCancelOnDisconnectTimeoutHandler;
import uk.co.real_logic.artio.fixp.FixPProtocolFactory;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.messages.CancelOnDisconnectOption;
import uk.co.real_logic.artio.messages.FixPProtocolType;
import uk.co.real_logic.artio.messages.InitialAcceptedSessionOwner;
import uk.co.real_logic.artio.session.CancelOnDisconnectTimeoutHandler;
import uk.co.real_logic.artio.session.ResendRequestController;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;
import uk.co.real_logic.artio.session.SessionIdStrategy;
import uk.co.real_logic.artio.timing.HistogramHandler;
import uk.co.real_logic.artio.validation.*;

import java.io.File;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.agrona.BitUtil.findNextPositivePowerOfTwo;
import static org.agrona.SystemUtil.getBoolean;
import static org.agrona.SystemUtil.getInteger;
import static uk.co.real_logic.artio.AtomicBuffers.checkAligned;
import static uk.co.real_logic.artio.admin.ArtioAdminConfiguration.DEFAULT_INBOUND_ADMIN_STREAM_ID;
import static uk.co.real_logic.artio.admin.ArtioAdminConfiguration.DEFAULT_OUTBOUND_ADMIN_STREAM_ID;
import static uk.co.real_logic.artio.dictionary.generation.CodecUtil.MISSING_INT;
import static uk.co.real_logic.artio.engine.FixEngine.ENGINE_LIBRARY_ID;
import static uk.co.real_logic.artio.engine.logger.ReplayIndexDescriptor.HEADER_FILE_SIZE;
import static uk.co.real_logic.artio.engine.logger.ReplayIndexDescriptor.MAX_FILE_SEGMENT_CAPACITY;
import static uk.co.real_logic.artio.library.SessionConfiguration.*;
import static uk.co.real_logic.artio.messages.CancelOnDisconnectOption.DO_NOT_CANCEL_ON_DISCONNECT_OR_LOGOUT;
import static uk.co.real_logic.artio.messages.FixPProtocolType.ILINK_3;
import static uk.co.real_logic.artio.validation.SessionPersistenceStrategy.alwaysTransient;

/**
 * Configuration that exists for the entire duration of a fix gateway. Some options are configurable via
 * commandline properties. Setters override commandline properties, not the other way around.
 * <p>
 * See setters or properties for documentation of what specific configuration options do.
 * <p>
 * NB: DO NOT REUSE this object over multiple {@code FixEngine.launch(EngineConfiguration)} calls.
 *
 * @see FixEngine
 */
public final class EngineConfiguration extends CommonConfiguration implements AutoCloseable
{
    // ------------------------------------------------
    //          Configuration Properties
    // ------------------------------------------------

    /**
     * Property name for the directory to log archive data into
     */
    public static final String LOG_FILE_DIR_PROP = "logging.dir";

    /**
     * Property name for maximum number of records in logging index files
     */
    public static final String REPLAY_INDEX_RECORD_CAPACITY_PROP = "logging.index.records";

    /**
     * Property name for enabling or disabling checksum calculation for index files
     */
    public static final String INDEX_CHECKSUM_ENABLED_PROP = "logging.checksum.enabled";

    // Care needs to be taken when setting the fragment limits, and buffer sizes
    // The inbound bytes received and buffer sizes should always be set low enough
    // that fragments will be read off of the TCP connections slower
    // that they can be written onto them.

    /**
     * Property name for the max number of messages to read from libraries.
     */
    public static final String OUTBOUND_LIBRARY_FRAGMENT_LIMIT_PROP = "fix.core.outbound_fragment_limit";
    /**
     * Property name for the max number of messages to read from replayer.
     */
    public static final String REPLAY_FRAGMENT_LIMIT_PROP = "fix.core.replay_fragment_limit";
    /**
     * Property name for the max number of bytes to read from all TCP Connections.
     */
    public static final String INBOUND_BYTES_RECEIVED_LIMIT_PROP = "fix.core.inbound_bytes_limit";
    /**
     * Property name for the size in bytes of the receiver end point's framing buffer.
     */
    public static final String RECEIVER_BUFFER_SIZE_PROP = "fix.core.receiver_buffer_size";
    /**
     * Property name for the size in bytes of the TCP socket's receive buffer.
     */
    public static final String RECEIVER_SOCKET_BUFFER_SIZE_PROP = "fix.core.receiver_socket_buffer_size";
    /**
     * Property name for the size in bytes of the TCP socket's send buffer.
     */
    public static final String SENDER_SOCKET_BUFFER_SIZE_PROP = "fix.core.sender_socket_buffer_size";
    /**
     * Property name for the size in bytes of the sequence number cache file
     */
    public static final String SEQUENCE_NUMBER_INDEX_SIZE_PROP = "fix.core.sequence_number_cache_size";
    /**
     * Property name for the size in bytes of the session id file
     */
    public static final String SESSION_ID_BUFFER_SIZE_PROP = "fix.core.session_id_file_size";
    /**
     * Property name for the maximum number of bytes to allow in the quarantine buffer before disconnection
     */
    public static final String SENDER_MAX_BYTES_IN_BUFFER_PROP = "fix.core.sender_max_bytes_in_buffer";
    /**
     * Property name for the timeout before a connection that hasn't sent a logon is disconnected
     */
    public static final String NO_LOGON_DISCONNECT_TIMEOUT_PROP = "fix.core.no_logon_disconnect";

    // ------------------------------------------------
    //          Configuration Defaults
    // ------------------------------------------------

    public static final String DEFAULT_LOG_FILE_DIR = "logs";
    public static final int DEFAULT_REPLAY_INDEX_RECORD_CAPACITY = 262144;
    public static final int DEFAULT_REPLAY_INDEX_SEGMENT_CAPACITY = 65536;
    public static final int DEFAULT_LOGGER_CACHE_NUM_SETS = 8;
    public static final int DEFAULT_LOGGER_CACHE_SET_SIZE = 4;

    public static final int DEFAULT_OUTBOUND_LIBRARY_FRAGMENT_LIMIT = 20;
    public static final int DEFAULT_REPLAY_FRAGMENT_LIMIT = 5;
    public static final int DEFAULT_INBOUND_BYTES_RECEIVED_LIMIT = 8 * 1024;
    public static final int DEFAULT_RECEIVER_BUFFER_SIZE = 16 * 1024;
    public static final int DEFAULT_RECEIVER_SOCKET_BUFFER_SIZE = 1024 * 1024;
    public static final int DEFAULT_SENDER_SOCKET_BUFFER_SIZE = 1024 * 1024;
    public static final int DEFAULT_SEQUENCE_NUMBER_INDEX_SIZE = 8 * 1024 * 1024;
    public static final int DEFAULT_SESSION_ID_BUFFER_SIZE = 4 * 1024 * 1024;
    public static final int DEFAULT_SENDER_MAX_BYTES_IN_BUFFER = 4 * 1024 * 1024;
    public static final int DEFAULT_REPLAY_POSITION_BUFFER_SIZE = 4 * 1024;
    public static final int DEFAULT_NO_LOGON_DISCONNECT_TIMEOUT_IN_MS = (int)SECONDS.toMillis(5);
    public static final String DEFAULT_SESSION_ID_FILE = "session_id_buffer";
    public static final String DEFAULT_FIXP_ID_FILE = "fixp_id_buffer";
    public static final String DEFAULT_SEQUENCE_NUMBERS_SENT_FILE = "sequence_numbers_sent";
    public static final String DEFAULT_SEQUENCE_NUMBERS_RECEIVED_FILE = "sequence_numbers_received";
    public static final long DEFAULT_SLOW_CONSUMER_TIMEOUT_IN_MS = 10_000;
    public static final ReplayHandler DEFAULT_REPLAY_HANDLER =
        (buffer, offset, length, libraryId, sessionId, sequenceIndex, messageType) ->
        {
        };
    public static final FixPRetransmitHandler DEFAULT_BINARY_FIXP_RETRANSMIT_HANDLER =
        (templateId, buffer, offset, blockLength, version) ->
        {
        };

    /** Unmodifiable set of defaults, please make a copy if you wish to modify them. */
    public static final Set<String> DEFAULT_GAPFILL_ON_REPLAY_MESSAGE_TYPES;
    public static final long DEFAULT_INDEX_FILE_STATE_FLUSH_TIMEOUT_IN_MS = 10_000;
    public static final long DEFAULT_AUTHENTICATION_TIMEOUT_IN_MS = 60_000;
    public static final int DEFAULT_MAX_CONCURRENT_SESSION_REPLAYS = 5;
    public static final long DEFAULT_DUPLICATE_ENGINE_TIMEOUT_IN_MS = SECONDS.toMillis(10);
    public static final int NO_THROTTLE_WINDOW = MISSING_INT;
    public static final int DEFAULT_THROTTLE_BUSINESS_REJECT_REASON = 99;
    public static final boolean DEFAULT_INDEX_CHECKSUM_ENABLED = true;

    public static final long MAX_COD_TIMEOUT_IN_NS = 60_000_000_000L;
    public static final long MAX_COD_TIMEOUT_IN_MS = 60_000L;

    public static final long DEFAULT_TIME_INDEX_FLUSH_INTERVAL_IN_NS = TimeUnit.SECONDS.toNanos(1);

    static
    {
        final Set<String> defaultGapFillOnReplayMessageTypes = new HashSet<>();
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.LOGON_MESSAGE_TYPE_STR);
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.LOGOUT_MESSAGE_TYPE_STR);
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.RESEND_REQUEST_MESSAGE_TYPE_STR);
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.HEARTBEAT_MESSAGE_TYPE_STR);
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.TEST_REQUEST_MESSAGE_TYPE_STR);
        defaultGapFillOnReplayMessageTypes.add(SessionConstants.SEQUENCE_RESET_TYPE_STR);
        DEFAULT_GAPFILL_ON_REPLAY_MESSAGE_TYPES = Collections.unmodifiableSet(defaultGapFillOnReplayMessageTypes);
    }

    public static final int DEFAULT_OUTBOUND_REPLAY_STREAM = 3;
    public static final int DEFAULT_ARCHIVE_REPLAY_STREAM = 4;
    public static final int DEFAULT_ARCHIVE_SCANNER_STREAM = 5;
    public static final int DEFAULT_REPRODUCTION_LOG_STREAM = 6;
    public static final int DEFAULT_REPRODUCTION_REPLAY_STREAM = 7;

    public static final int DEFAULT_INITIAL_SEQUENCE_INDEX = 0;
    public static final int DEFAULT_CANCEL_ON_DISCONNECT_TIMEOUT_WINDOW_IN_MS = 0;

    private String host = null;
    private int port;
    private int replayIndexFileRecordCapacity;
    private int replayIndexSegmentRecordCapacity;
    private String logFileDir;
    private int loggerCacheNumSets;
    private int loggerCacheSetSize;
    private boolean logInboundMessages;
    private boolean logOutboundMessages;
    private boolean printStartupWarnings;
    private IdleStrategy framerIdleStrategy;
    private IdleStrategy archiverIdleStrategy;
    private AtomicBuffer sentSequenceNumberBuffer;
    private AtomicBuffer receivedSequenceNumberBuffer;
    private MappedFile sentSequenceNumberIndex;
    private MappedFile receivedSequenceNumberIndex;
    private MappedFile sessionIdBuffer;
    private MappedFile fixPBuffer;
    private SessionIdGenerator sessionIdGenerator;
    private Set<String> gapfillOnReplayMessageTypes;
    private IntHashSet gapfillOnRetransmitILinkTemplateIds;
    private final AeronArchive.Context archiveContext;
    private AeronArchive.Context archiveContextClone;
    private Aeron.Context aeronContextClone;

    private int outboundLibraryFragmentLimit;
    private int replayFragmentLimit;
    private int inboundBytesReceivedLimit;
    private int receiverBufferSize;
    private int receiverSocketBufferSize;
    private int senderSocketBufferSize;
    private final int sequenceNumberIndexSize;
    private final int sessionIdBufferSize;
    private int senderMaxBytesInBuffer;
    private int noLogonDisconnectTimeoutInMs;
    private boolean indexChecksumEnabled;

    private String libraryAeronChannel;
    private Function<EngineConfiguration, TcpChannelSupplier> channelSupplierFactory;
    private SessionPersistenceStrategy sessionPersistenceStrategy;
    private long slowConsumerTimeoutInMs;
    private EngineScheduler scheduler;
    private ReplayHandler replayHandler;
    private FixPRetransmitHandler fixPRetransmitHandler;
    private int outboundReplayStream;
    private int archiveReplayStream;
    private int reproductionLogStream;
    private int reproductionReplayStream;
    private boolean acceptedSessionClosedResendInterval;
    private int acceptedSessionResendRequestChunkSize;
    private boolean acceptedSessionSendRedundantResendRequests;
    private boolean acceptedEnableLastMsgSeqNumProcessed;
    private InitialAcceptedSessionOwner initialAcceptedSessionOwner;
    private AuthenticationStrategy authenticationStrategy;
    private FixPAuthenticationStrategy fixPAuthenticationStrategy;
    private long indexFileStateFlushTimeoutInMs;
    private FixDictionary acceptorfixDictionary;
    private boolean lookupDefaultAcceptorfixDictionary;
    private final Map<String, FixDictionary> acceptorFixDictionaryOverrides;
    private boolean deleteLogFileDirOnStart;
    private long authenticationTimeoutInMs;
    private boolean bindAtStartup;
    private int initialSequenceIndex;
    private MessageTimingHandler messageTimingHandler;
    private int maxConcurrentSessionReplays;
    private int replayPositionBufferSize;
    private long duplicateEngineTimeoutInMs;
    private boolean errorIfDuplicateEngineDetected;
    private int inboundAdminStream;
    private int outboundAdminStream;
    private FixPProtocolType acceptorFixPProtocol;
    private CancelOnDisconnectTimeoutHandler cancelOnDisconnectTimeoutHandler;
    private FixPCancelOnDisconnectTimeoutHandler fixPCancelOnDisconnectTimeoutHandler;
    private int throttleWindowInMs;
    private int throttleLimitOfMessages;
    private int throttleBusinessRejectReason;
    private long timeIndexReplayFlushIntervalInNs;
    private CancelOnDisconnectOption cancelOnDisconnectOption;
    private int cancelOnDisconnectTimeoutWindowInMs;
    private long initialConnectionId;
    private long framerCycleThresholdNs;
    private long indexerCycleThresholdNs;

    private EngineReproductionConfiguration reproductionConfiguration;
    private ReproductionMessageHandler reproductionMessageHandler;
    private boolean writeReproductionLog;

    /**
     * Construct a EngineConfiguration using default values and loading from system properties.
     */
    public EngineConfiguration()
    {
        this(System.getProperties());
    }

    /**
     * Construct a EngineConfiguration using default values loaded from the supplied properties.
     *
     * @param properties to load the configuration from.
     */
    public EngineConfiguration(final Properties properties)
    {
        super(properties);

        this.host = null;
        this.replayIndexFileRecordCapacity = getInteger(
            properties, REPLAY_INDEX_RECORD_CAPACITY_PROP, DEFAULT_REPLAY_INDEX_RECORD_CAPACITY);
        this.replayIndexSegmentRecordCapacity = DEFAULT_REPLAY_INDEX_SEGMENT_CAPACITY;
        this.logFileDir = SystemUtil.getProperty(properties, LOG_FILE_DIR_PROP, DEFAULT_LOG_FILE_DIR);
        this.loggerCacheNumSets = DEFAULT_LOGGER_CACHE_NUM_SETS;
        this.loggerCacheSetSize = DEFAULT_LOGGER_CACHE_SET_SIZE;
        this.logInboundMessages = true;
        this.logOutboundMessages = true;
        this.printStartupWarnings = true;
        this.framerIdleStrategy = backoffIdleStrategy(properties);
        this.archiverIdleStrategy = backoffIdleStrategy(properties);
        this.gapfillOnReplayMessageTypes = new HashSet<>(DEFAULT_GAPFILL_ON_REPLAY_MESSAGE_TYPES);
        this.gapfillOnRetransmitILinkTemplateIds = new IntHashSet();
        this.archiveContext = new AeronArchive.Context(properties);

        this.outboundLibraryFragmentLimit =
            getInteger(properties, OUTBOUND_LIBRARY_FRAGMENT_LIMIT_PROP, DEFAULT_OUTBOUND_LIBRARY_FRAGMENT_LIMIT);
        this.replayFragmentLimit =
            getInteger(properties, REPLAY_FRAGMENT_LIMIT_PROP, DEFAULT_REPLAY_FRAGMENT_LIMIT);
        this.inboundBytesReceivedLimit =
            getInteger(properties, INBOUND_BYTES_RECEIVED_LIMIT_PROP, DEFAULT_INBOUND_BYTES_RECEIVED_LIMIT);
        this.receiverBufferSize =
            getInteger(properties, RECEIVER_BUFFER_SIZE_PROP, DEFAULT_RECEIVER_BUFFER_SIZE);
        this.receiverSocketBufferSize =
            getInteger(properties, RECEIVER_SOCKET_BUFFER_SIZE_PROP, DEFAULT_RECEIVER_SOCKET_BUFFER_SIZE);
        this.senderSocketBufferSize =
            getInteger(properties, SENDER_SOCKET_BUFFER_SIZE_PROP, DEFAULT_SENDER_SOCKET_BUFFER_SIZE);
        this.sequenceNumberIndexSize =
            getInteger(properties, SEQUENCE_NUMBER_INDEX_SIZE_PROP, DEFAULT_SEQUENCE_NUMBER_INDEX_SIZE);
        this.sessionIdBufferSize =
            getInteger(properties, SESSION_ID_BUFFER_SIZE_PROP, DEFAULT_SESSION_ID_BUFFER_SIZE);
        this.senderMaxBytesInBuffer =
            getInteger(properties, SENDER_MAX_BYTES_IN_BUFFER_PROP, DEFAULT_SENDER_MAX_BYTES_IN_BUFFER);
        this.noLogonDisconnectTimeoutInMs =
            getInteger(properties, NO_LOGON_DISCONNECT_TIMEOUT_PROP, DEFAULT_NO_LOGON_DISCONNECT_TIMEOUT_IN_MS);
        this.indexChecksumEnabled = getBoolean(properties, INDEX_CHECKSUM_ENABLED_PROP, DEFAULT_INDEX_CHECKSUM_ENABLED);

        this.libraryAeronChannel = null;
        this.channelSupplierFactory = DefaultTcpChannelSupplier::new;
        this.slowConsumerTimeoutInMs = DEFAULT_SLOW_CONSUMER_TIMEOUT_IN_MS;
        this.scheduler = new DefaultEngineScheduler();
        this.replayHandler = DEFAULT_REPLAY_HANDLER;
        this.fixPRetransmitHandler = DEFAULT_BINARY_FIXP_RETRANSMIT_HANDLER;
        this.outboundReplayStream = DEFAULT_OUTBOUND_REPLAY_STREAM;
        this.archiveReplayStream = DEFAULT_ARCHIVE_REPLAY_STREAM;
        this.reproductionLogStream = DEFAULT_REPRODUCTION_LOG_STREAM;
        this.reproductionReplayStream = DEFAULT_REPRODUCTION_REPLAY_STREAM;
        this.acceptedSessionClosedResendInterval = DEFAULT_CLOSED_RESEND_INTERVAL;
        this.acceptedSessionResendRequestChunkSize = NO_RESEND_REQUEST_CHUNK_SIZE;
        this.acceptedSessionSendRedundantResendRequests = DEFAULT_SEND_REDUNDANT_RESEND_REQUESTS;
        this.acceptedEnableLastMsgSeqNumProcessed = DEFAULT_ENABLE_LAST_MSG_SEQ_NUM_PROCESSED;
        this.initialAcceptedSessionOwner = InitialAcceptedSessionOwner.ENGINE;
        this.authenticationStrategy = AuthenticationStrategy.none();
        this.fixPAuthenticationStrategy = FixPAuthenticationStrategy.none();
        this.indexFileStateFlushTimeoutInMs = DEFAULT_INDEX_FILE_STATE_FLUSH_TIMEOUT_IN_MS;
        this.lookupDefaultAcceptorfixDictionary = true;
        this.acceptorFixDictionaryOverrides = new HashMap<>();
        this.deleteLogFileDirOnStart = false;
        this.authenticationTimeoutInMs = DEFAULT_AUTHENTICATION_TIMEOUT_IN_MS;
        this.bindAtStartup = false;
        this.initialSequenceIndex = DEFAULT_INITIAL_SEQUENCE_INDEX;
        this.messageTimingHandler = null;
        this.maxConcurrentSessionReplays = DEFAULT_MAX_CONCURRENT_SESSION_REPLAYS;
        this.replayPositionBufferSize = DEFAULT_REPLAY_POSITION_BUFFER_SIZE;
        this.duplicateEngineTimeoutInMs = DEFAULT_DUPLICATE_ENGINE_TIMEOUT_IN_MS;
        this.errorIfDuplicateEngineDetected = true;
        this.inboundAdminStream = DEFAULT_INBOUND_ADMIN_STREAM_ID;
        this.outboundAdminStream = DEFAULT_OUTBOUND_ADMIN_STREAM_ID;
        this.acceptorFixPProtocol = null;
        this.cancelOnDisconnectTimeoutHandler = null;
        this.fixPCancelOnDisconnectTimeoutHandler = null;
        this.throttleWindowInMs = NO_THROTTLE_WINDOW;
        this.throttleLimitOfMessages = NO_THROTTLE_WINDOW;
        this.throttleBusinessRejectReason = DEFAULT_THROTTLE_BUSINESS_REJECT_REASON;
        this.timeIndexReplayFlushIntervalInNs = DEFAULT_TIME_INDEX_FLUSH_INTERVAL_IN_NS;
        this.cancelOnDisconnectOption = DO_NOT_CANCEL_ON_DISCONNECT_OR_LOGOUT;
        this.cancelOnDisconnectTimeoutWindowInMs = DEFAULT_CANCEL_ON_DISCONNECT_TIMEOUT_WINDOW_IN_MS;
        this.initialConnectionId = (long)(Math.random() * Long.MAX_VALUE);
        this.framerCycleThresholdNs = DEFAULT_CYCLE_THRESHOLD_NS;
        this.indexerCycleThresholdNs = DEFAULT_CYCLE_THRESHOLD_NS;

        this.reproductionMessageHandler = (connectionId, bytes) ->
        {
        };
        this.writeReproductionLog = false;
    }

    // ---------------------
    // BEGIN SETTERS
    // ---------------------

    /**
     * Sets the local address to bind to when the Gateway is used to accept connections.
     * <p>
     * Optional. If set defaults {@link #bindAtStartup(boolean)} to true. Care should be taken with the
     * initialisation order of these options.
     *
     * @param host the hostname to bind to.
     * @param port the port to bind to.
     * @return this
     */
    public EngineConfiguration bindTo(final String host, final int port)
    {
        Objects.requireNonNull(host, "host");
        this.host = host;
        this.port = port;
        bindAtStartup(true);
        return this;
    }

    /**
     * Controls whether the engine should eagerly bind the network interface at startup when {@link #bindTo(String, int)}
     * is used, or whether it is delayed until {@link FixEngine#bind()} is invoked. If used in conjunction with
     * {@link InitialAcceptedSessionOwner#SOLE_LIBRARY} then the binding operation will be delayed until the library
     * is connected.
     *
     * @param bindAtStartup false to delay binding until {@link FixEngine#bind()} is invoked.
     * @return this
     */
    public EngineConfiguration bindAtStartup(final boolean bindAtStartup)
    {
        this.bindAtStartup = bindAtStartup;
        return this;
    }

    /**
     * Configures the engine to accept the provided FIXP connections. The Engine no longer accepts
     * regular FIX protocol connections and only accepts this binary protocol. Protocol must be a valid acceptor
     * protocol.
     *
     * Automatically sets
     * <code>lookupDefaultAcceptorfixDictionary(false)</code>
     *
     * @param acceptorFixPProtocol the protocol to accept
     * @return this
     * @throws IllegalArgumentException if acceptorFixPProtocol isn't a valid protocol
     */
    public EngineConfiguration acceptFixPProtocol(final FixPProtocolType acceptorFixPProtocol)
    {
        if (!FixPProtocolFactory.isAcceptorImplemented(acceptorFixPProtocol))
        {
            throw new IllegalArgumentException(acceptorFixPProtocol + " isn't a valid acceptor protocol");
        }

        this.acceptorFixPProtocol = acceptorFixPProtocol;
        lookupDefaultAcceptorfixDictionary = false;
        return this;
    }

    /**
     * Sets the receiver buffer size. This determines the maximum size of message that can be
     * received over the wire.
     *
     * @param receiverBufferSize the receiver buffer size.
     * @return this
     * @see CommonConfiguration#sessionBufferSize(int)
     * @see EngineConfiguration#RECEIVER_BUFFER_SIZE_PROP
     */
    public EngineConfiguration receiverBufferSize(final int receiverBufferSize)
    {
        this.receiverBufferSize = receiverBufferSize;
        return this;
    }

    /**
     * Sets the receiver socket buffer size.
     *
     * @param receiverSocketBufferSize the receiver socket buffer size.
     * @return this
     * @see EngineConfiguration#RECEIVER_SOCKET_BUFFER_SIZE_PROP
     */
    public EngineConfiguration receiverSocketBufferSize(final int receiverSocketBufferSize)
    {
        this.receiverSocketBufferSize = receiverSocketBufferSize;
        return this;
    }

    /**
     * Sets the sender socket buffer size.
     *
     * @param senderSocketBufferSize the receiver socket buffer size.
     * @return this
     * @see EngineConfiguration#SENDER_SOCKET_BUFFER_SIZE_PROP
     */
    public EngineConfiguration senderSocketBufferSize(final int senderSocketBufferSize)
    {
        this.senderSocketBufferSize = senderSocketBufferSize;
        return this;
    }

    /**
     * Sets the directory to store log files in.
     *
     * @param logFileDir the directory to store log files in.
     * @return this
     * @see EngineConfiguration#LOG_FILE_DIR_PROP
     */
    public EngineConfiguration logFileDir(final String logFileDir)
    {
        this.logFileDir = logFileDir;
        return this;
    }

    /**
     * Sets the maximum size of index files. as calculated by the number of records that can be stored per FIX session.
     * In business terms this is maximum number of messages back in history that Artio can respond to resend requests
     * from. Each session's index storage is divided into segments, the size of a segment is configured by
     * {@link #replayIndexSegmentRecordCapacity(int)}.
     *
     * If this isn't a power of two, then the next positive power of two will be used.
     *
     * {@link #replayIndexFileCapacityToBytes(int)} can be used in order to calculate the maximum space required per
     * FIX session.
     *
     * @param replayIndexFileRecordCapacity the number of fix messages to keep track of the replay index.
     * @return this
     */
    public EngineConfiguration replayIndexFileRecordCapacity(final int replayIndexFileRecordCapacity)
    {
        this.replayIndexFileRecordCapacity = findNextPositivePowerOfTwo(replayIndexFileRecordCapacity);
        return this;
    }

    /**
     * Sets the capacity of an individual segment file. See {@link #replayIndexFileRecordCapacity(int)} for more
     * details.
     *
     * If this isn't a power of two, then the next positive power of two will be used.
     *
     * @param indexSegmentCapacityInRecords the capacity of an individual segment file
     * @throws IllegalArgumentException if the capacity is outside of the supported range
     * @return this
     */
    public EngineConfiguration replayIndexSegmentRecordCapacity(final int indexSegmentCapacityInRecords)
    {
        this.replayIndexSegmentRecordCapacity = findNextPositivePowerOfTwo(indexSegmentCapacityInRecords);
        if (replayIndexSegmentRecordCapacity > MAX_FILE_SEGMENT_CAPACITY || replayIndexSegmentRecordCapacity < 0)
        {
            throw new IllegalArgumentException("replayIndexSegmentRecordCapacity cannot be > " +
                MAX_FILE_SEGMENT_CAPACITY + " or < 0 but is set to " + indexSegmentCapacityInRecords);
        }
        return this;
    }

    /**
     * Convert the number of records in a replay index file to a file size. Note: because replay index file sizes must
     * be a power of two this method can return a file size greater than the requested number of records but never less.
     *
     * @param requestedNumberOfRecordsToStore the number of records to store in the replay index.
     * @return the replay index file size in bytes
     */
    public static long replayIndexFileCapacityToBytes(final int requestedNumberOfRecordsToStore)
    {
        return HEADER_FILE_SIZE + ReplayIndexDescriptor.RECORD_LENGTH *
            (long)findNextPositivePowerOfTwo(requestedNumberOfRecordsToStore);
    }

    /**
     * Sets the set size of the logger's caches. This is currently only used by the ReplayQuery size. See
     * {@link Long2ObjectCache} for guidance on how to adjust the number of sets and the set size.
     * <p>
     * The ReplayQuery class has a caches of open memory mapped files which it queries
     * into. Replay queries are used by Artio in response to FIX resend requests, the memory mapped files themselves
     * are cached between resend requests since it's often the case that a few FIX sessions are often responsible for
     * most resend requests.
     * <p>
     * This and {@link #loggerCacheNumSets} controls the size of those caches.
     * The {@link #loggerCacheNumSets} should be increased if you see files being opened/closed in that area too
     * frequently.
     *
     * @param loggerCacheSetSize the set size of the logger's caches.
     * @return this
     */
    public EngineConfiguration loggerCacheSetSize(final int loggerCacheSetSize)
    {
        this.loggerCacheSetSize = loggerCacheSetSize;
        return this;
    }

    /**
     * Sets the number of sets of in the logger's caches.
     *
     * @see #loggerCacheSetSize(int)
     *
     * @param loggerCacheNumSets the number of sets of in the logger's caches.
     * @return this
     */
    public EngineConfiguration loggerCacheNumSets(final int loggerCacheNumSets)
    {
        this.loggerCacheNumSets = loggerCacheNumSets;
        return this;
    }

    /**
     * Sets logging of inbound messages.
     * <p>
     * Switch off if you don't want the logging system to store all inbound messages in the archival system.
     * <p>
     * Default: true.
     *
     * NB: if this configuration parameter is switched off then any replay requests will be gap filled.
     *
     * @param logInboundMessages logging of inbound messages.
     * @return this
     */
    public EngineConfiguration logInboundMessages(final boolean logInboundMessages)
    {
        this.logInboundMessages = logInboundMessages;
        return this;
    }

    /**
     * Sets logging of outbound messages.
     * <p>
     * Switch off if you don't want the logging system to store all outbound messages.
     * <b>NB:</b> take care if you switch this off as message replay won't work.
     * <p>
     * Default: true.
     *
     * @param logOutboundMessages logging of outbound messages.
     * @return this
     */
    public EngineConfiguration logOutboundMessages(final boolean logOutboundMessages)
    {
        this.logOutboundMessages = logOutboundMessages;
        return this;
    }

    public EngineConfiguration printStartupWarnings(final boolean printStartupWarnings)
    {
        this.printStartupWarnings = printStartupWarnings;
        return this;
    }

    /**
     * Sets the idle strategy for the Framer thread.
     *
     * @param framerIdleStrategy the idle strategy for the Framer thread.
     * @return this
     */
    public EngineConfiguration framerIdleStrategy(final IdleStrategy framerIdleStrategy)
    {
        this.framerIdleStrategy = framerIdleStrategy;
        return this;
    }

    /**
     * Sets the idle strategy for the Logger thread.
     *
     * @param archiverIdleStrategy the idle strategy for the Logger thread.
     * @return this
     */
    public EngineConfiguration archiverIdleStrategy(final IdleStrategy archiverIdleStrategy)
    {
        this.archiverIdleStrategy = archiverIdleStrategy;
        return this;
    }

    /**
     * Sets the fragment limit for the subscription to outbound messages from libraries.
     *
     * @param outboundLibraryFragmentLimit the fragment limit for the subscription to outbound messages from libraries.
     * @return this
     * @see EngineConfiguration#OUTBOUND_LIBRARY_FRAGMENT_LIMIT_PROP
     */
    public EngineConfiguration outboundLibraryFragmentLimit(final int outboundLibraryFragmentLimit)
    {
        this.outboundLibraryFragmentLimit = outboundLibraryFragmentLimit;
        return this;
    }

    /**
     * Sets the fragment limit for the subscription to messages from the replayer.
     *
     * @param outboundReplayFragmentLimit the fragment limit for the subscription to messages from the replayer.
     * @return this
     * @see EngineConfiguration#REPLAY_FRAGMENT_LIMIT_PROP
     */
    public EngineConfiguration replayFragmentLimit(final int outboundReplayFragmentLimit)
    {
        this.replayFragmentLimit = outboundReplayFragmentLimit;
        return this;
    }

    /**
     * Sets the bytes limit for receiving inbound messages.
     *
     * @param inboundBytesReceivedLimit the bytes limit for receiving inbound messages.
     * @return this
     * @see EngineConfiguration#INBOUND_BYTES_RECEIVED_LIMIT_PROP
     */
    public EngineConfiguration inboundBytesReceivedLimit(final int inboundBytesReceivedLimit)
    {
        this.inboundBytesReceivedLimit = inboundBytesReceivedLimit;
        return this;
    }

    public EngineConfiguration senderMaxBytesInBuffer(final int senderMaxBytesInBuffer)
    {
        this.senderMaxBytesInBuffer = senderMaxBytesInBuffer;
        return this;
    }

    /**
     * Set the timeout in milliseconds for TCP connections which don't send a logon message.
     *
     * @param noLogonDisconnectTimeout the timeout in milliseconds for TCP connections which don't send a logon message
     * @return this
     */
    public EngineConfiguration noLogonDisconnectTimeoutInMs(final int noLogonDisconnectTimeout)
    {
        this.noLogonDisconnectTimeoutInMs = noLogonDisconnectTimeout;
        return this;
    }

    public EngineConfiguration channelSupplierFactory(final Function<EngineConfiguration, TcpChannelSupplier> value)
    {
        this.channelSupplierFactory = value;
        return this;
    }

    public EngineConfiguration sessionPersistenceStrategy(final SessionPersistenceStrategy sessionPersistenceStrategy)
    {
        this.sessionPersistenceStrategy = sessionPersistenceStrategy;
        return this;
    }

    public EngineConfiguration slowConsumerTimeoutInMs(final long slowConsumerTimeoutInMs)
    {
        this.slowConsumerTimeoutInMs = slowConsumerTimeoutInMs;
        return this;
    }

    public EngineConfiguration scheduler(final EngineScheduler scheduler)
    {
        this.scheduler = scheduler;
        return this;
    }

    /**
     * Sets the types of message that are gapfilled instead of replayed.
     *
     * When a resend request (2) arrives the gateway can choose to gap fill certain messages
     * instead of replaying them. A gap fill is implemented by sending a sequence reset message (4)
     * with it's gap fill flag set to true. This tells the FIX counter party that we won't be resending
     * those messages.
     *
     * By default Artio only gap fills administrative messages as the FIX spec demands. This method allows
     * you to customise it according to your needs.
     *
     * @see EngineConfiguration#DEFAULT_GAPFILL_ON_REPLAY_MESSAGE_TYPES
     * @param gapfillOnReplayMessageTypes the message types to gap fill
     * @return this
     */
    public EngineConfiguration gapfillOnReplayMessageTypes(final Set<String> gapfillOnReplayMessageTypes)
    {
        this.gapfillOnReplayMessageTypes = gapfillOnReplayMessageTypes;
        return this;
    }

    /**
     * Sets the types of template ids that are gapfilled instead of replayed in an Ilink3 connection.
     *
     * When a NotApplied message is handled by retransmitting message not all messages need to be retransmitted.
     * A gap fill here is implemented by sending a sequence message.
     *
     * @param gapfillOnRetransmitILinkTemplateIds the template ids to gap fill
     * @return this
     */
    public EngineConfiguration gapfillOnRetransmitILinkTemplateIds(
        final IntHashSet gapfillOnRetransmitILinkTemplateIds)
    {
        this.gapfillOnRetransmitILinkTemplateIds = gapfillOnRetransmitILinkTemplateIds;
        return this;
    }

    /**
     * Sets a handler that will be invoked when a message is replayed.
     *
     * @param replayHandler the replay handler
     * @return this
     */
    public EngineConfiguration replayHandler(final ReplayHandler replayHandler)
    {
        this.replayHandler = replayHandler;
        return this;
    }

    /**
     * Sets a handler that will be invoked when an iLink3 message is replayed.
     *
     * This configuration option has been deprecated - please use
     * {@link #fixPRetransmitHandler(FixPRetransmitHandler)} instead.
     *
     * @param iLink3RetransmitHandler the replay handler
     * @return this
     */
    @Deprecated
    public EngineConfiguration iLink3RetransmitHandler(final ILink3RetransmitHandler iLink3RetransmitHandler)
    {
        this.fixPRetransmitHandler = iLink3RetransmitHandler;
        return this;
    }

    /**
     * Sets a handler that will be invoked when an iLink3 message is replayed.
     *
     * @param fixPRetransmitHandler the replay handler
     * @return this
     */
    public EngineConfiguration fixPRetransmitHandler(
        final FixPRetransmitHandler fixPRetransmitHandler)
    {
        this.fixPRetransmitHandler = fixPRetransmitHandler;
        return this;
    }

    public EngineConfiguration outboundReplayStream(final int outboundReplayStream)
    {
        this.outboundReplayStream = outboundReplayStream;
        return this;
    }

    public EngineConfiguration archiveReplayStream(final int archiveReplayStream)
    {
        this.archiveReplayStream = archiveReplayStream;
        return this;
    }

    /**
     * Sets the {@link SessionConfiguration#closedResendInterval()} property for accepted Sessions.
     *
     * @param acceptedSessionClosedResendInterval the {@link SessionConfiguration#closedResendInterval()} property for
     *                                            accepted Sessions.
     * @return this
     */
    public EngineConfiguration acceptedSessionClosedResendInterval(final boolean acceptedSessionClosedResendInterval)
    {
        this.acceptedSessionClosedResendInterval = acceptedSessionClosedResendInterval;
        return this;
    }

    /**
     * Sets the {@link SessionConfiguration#resendRequestChunkSize()} property for accepted Sessions.
     *
     * @param acceptedSessionResendRequestChunkSize the {@link SessionConfiguration#resendRequestChunkSize()} property
     *                                              for accepted Sessions.
     * @return this
     */
    public EngineConfiguration acceptedSessionResendRequestChunkSize(final int acceptedSessionResendRequestChunkSize)
    {
        this.acceptedSessionResendRequestChunkSize = acceptedSessionResendRequestChunkSize;
        return this;
    }

    /**
     * Sets the {@link SessionConfiguration#sendRedundantResendRequests()} property for accepted Sessions.
     *
     * @param acceptedSessionSendRedundantResendRequests the {@link SessionConfiguration#sendRedundantResendRequests()}
     *                                                   property for accepted Sessions.
     * @return this
     */
    public EngineConfiguration acceptedSessionSendRedundantResendRequests(
        final boolean acceptedSessionSendRedundantResendRequests)
    {
        this.acceptedSessionSendRedundantResendRequests = acceptedSessionSendRedundantResendRequests;
        return this;
    }

    /**
     * Sets the {@link SessionConfiguration#enableLastMsgSeqNumProcessed()} property for accepted Sessions.
     *
     * @param acceptedEnableLastMsgSeqNumProcessed the {@link SessionConfiguration#enableLastMsgSeqNumProcessed()}
     *                                             property for accepted Sessions.
     * @return this
     */
    public EngineConfiguration acceptedEnableLastMsgSeqNumProcessed(
        final boolean acceptedEnableLastMsgSeqNumProcessed)
    {
        this.acceptedEnableLastMsgSeqNumProcessed = acceptedEnableLastMsgSeqNumProcessed;
        return this;
    }

    /**
     * Set whether accepted sessions are initially owned by the Engine or a Library - the default is
     * the Engine. When a FIX initiator initially connects to an Artio acceptor then by default this session is owned
     * by the Engine and Libraries can request ownership of the Session from the Engine. If <code>SOLE_LIBRARY</code>
     * mode is chosen then only a single library instance must connect.
     *
     * In sole
     * library mode the server side TCP port will automatically be bound when the sole library connects, and unbound
     * when it disconnects.
     *
     * @param initialAcceptedSessionOwner whether accepted sessions are initially owned by the Engine or a Library
     * @return this
     */
    public EngineConfiguration initialAcceptedSessionOwner(
        final InitialAcceptedSessionOwner initialAcceptedSessionOwner)
    {
        this.initialAcceptedSessionOwner = initialAcceptedSessionOwner;
        return this;
    }

    /**
     * Sets the aeron channel that libraries will use to communicate with this FixEngine instance.
     *
     * @param libraryAeronChannel the aeron channel that libraries will use to communicate with this FixEngine instance.
     * @return this
     */
    public EngineConfiguration libraryAeronChannel(final String libraryAeronChannel)
    {
        this.libraryAeronChannel = libraryAeronChannel;
        return this;
    }

    /**
     * Sets the authentication strategy of the FIX Engine to be used for FIX sessions, see
     * {@link AuthenticationStrategy} for details.
     * <p>
     * This only needs to be set if this FIX Engine is an acceptor and has no impact on an initiator.
     *
     * @param authenticationStrategy the authentication strategy to use.
     * @return this
     * @see EngineConfiguration#authenticationTimeoutInMs(long)
     */
    public EngineConfiguration authenticationStrategy(final AuthenticationStrategy authenticationStrategy)
    {
        Verify.notNull(authenticationStrategy, "authenticationStrategy");
        this.authenticationStrategy = authenticationStrategy;
        return this;
    }

    /**
     * Sets the authentication strategy of the FIX Engine to be used for FIXP sessions, see
     * {@link AuthenticationStrategy} for details.
     * <p>
     * This only needs to be set if this FIX Engine is an acceptor and has no impact on an initiator.
     *
     * @param fixPAuthenticationStrategy the authentication strategy to use.
     * @return this
     * @see EngineConfiguration#authenticationTimeoutInMs(long)
     */
    public EngineConfiguration fixPAuthenticationStrategy(final FixPAuthenticationStrategy fixPAuthenticationStrategy)
    {
        Verify.notNull(fixPAuthenticationStrategy, "fixPAuthenticationStrategy");
        this.fixPAuthenticationStrategy = fixPAuthenticationStrategy;
        return this;
    }

    public EngineConfiguration indexFileStateFlushTimeoutInMs(final long indexFileStateFlushTimeoutInMs)
    {
        this.indexFileStateFlushTimeoutInMs = indexFileStateFlushTimeoutInMs;
        return this;
    }

    /**
     * Specify a single acceptor FIX Dictionary. If an override for a given FIX version is specified using
     * {@link #overrideAcceptorFixDictionary(Class)} then this FIX Dictionary will be used as a catch-all for any
     * connections that don't match the versions in the overrides.
     *
     * Note, that if this dictionary isn't specified then the default path that is
     * generated by the CodecGenerationTool will be used.
     *
     * @param acceptorfixDictionary the Fix Dictionary used to parse messages when accepting an inbound connection.
     * @return this
     * @see EngineConfiguration#overrideAcceptorFixDictionary(Class)
     * @see AuthenticationProxy#accept(Class)
     */
    public EngineConfiguration acceptorfixDictionary(final Class<? extends FixDictionary> acceptorfixDictionary)
    {
        this.acceptorfixDictionary = FixDictionary.of(acceptorfixDictionary);
        return this;
    }

    /**
     * Can be used to disable the automated lookup of an acceptorFixDictionary. This is useful when you're not
     * using regular FIX as your protocol but something else for example - Artio's iLink3 support.
     *
     * @param lookupDefaultAcceptorfixDictionary true if you want to lookup a default acceptor fix dictionary (the
     *                                           default), false otherwise.
     * @return this
     */
    public EngineConfiguration lookupDefaultAcceptorfixDictionary(final boolean lookupDefaultAcceptorfixDictionary)
    {
        this.lookupDefaultAcceptorfixDictionary = lookupDefaultAcceptorfixDictionary;
        return this;
    }

    /**
     * Override the acceptor FIX Dictionary for a given beginString. The beginString to use is extracted from the
     * Provided FIX Dictionary. If you wish to use multiple FIX dictionaries based upon the logon message and they
     * both have the same beginString field then you should implement a custom {@link AuthenticationStrategy}
     * and use the {@link AuthenticationProxy#accept(Class)} method in order to specify the dictionary.
     *
     * @param fixDictionaryClass the FIX Dictionary to use
     * @return this
     * @see EngineConfiguration#acceptorfixDictionary(Class)
     * @see AuthenticationProxy#accept(Class)
     */
    public EngineConfiguration overrideAcceptorFixDictionary(final Class<? extends FixDictionary> fixDictionaryClass)
    {
        final FixDictionary dictionary = FixDictionary.of(fixDictionaryClass);
        this.acceptorFixDictionaryOverrides.put(dictionary.beginString(), dictionary);
        return this;
    }

    /**
     * Enable or disable the deleting of the {@link #logFileDir(String)} on startup. This defaults to
     * false. When set to true if the log file directory exists when the engine is started up then it will
     * be deleted. This is usually an undesirable behaviour in a production environment but it can be
     * very useful when using Artio in automated tests as any previous file system state will not
     * interfere with your test's repeatability.
     *
     * @param deleteLogFileDirOnStart true to enable or false to disable
     * @return this
     */
    public EngineConfiguration deleteLogFileDirOnStart(final boolean deleteLogFileDirOnStart)
    {
        this.deleteLogFileDirOnStart = deleteLogFileDirOnStart;
        return this;
    }

    /**
     * Sets the timeout to be used for the authentication process. It is possible for either a buggy implementation
     * or a malicious Logon message to cause the
     * {@link AuthenticationStrategy#authenticateAsync(AbstractLogonDecoder, AuthenticationProxy)} method to not invoke
     * its authentication proxy. As a result Artio implements a configurable timeout that will close the session if
     * the proxy isn't used within the timeout. This configuration option defines the length of that timeout.
     *
     * @param authenticationTimeoutInMs the timeout to be used for the authentication process.
     * @return this
     * @see EngineConfiguration#authenticationStrategy(AuthenticationStrategy)
     */
    public EngineConfiguration authenticationTimeoutInMs(final long authenticationTimeoutInMs)
    {
        this.authenticationTimeoutInMs = authenticationTimeoutInMs;
        return this;
    }

    /**
     * Sets the message timing handler for this Engine instance.
     *
     * @param messageTimingHandler the message timing handler for this Engine instance.
     * @return this
     */
    public EngineConfiguration messageTimingHandler(final MessageTimingHandler messageTimingHandler)
    {
        this.messageTimingHandler = messageTimingHandler;
        return this;
    }

    /**
     * Enables Artio's message throttle. If a session starts to send more messages than the specified throttle limit
     * then Artio will drop those messages as efficiently as possible and reply to the messages with a business reject.
     * The time window is applied as a rolling manner. This can be overriden on a per session basis at runtime using
     * {@link uk.co.real_logic.artio.session.Session#throttleMessagesAt(int, int)}.
     *
     * @param throttleWindowInMs the time window to apply the throttle over.
     * @param throttleLimitOfMessages the maximum number of messages that can be received within the time window.
     * @throws IllegalArgumentException if either parameter is &lt; 1.
     * @return this
     */
    public EngineConfiguration enableMessageThrottle(final int throttleWindowInMs, final int throttleLimitOfMessages)
    {
        validateMessageThrottleOptions(throttleWindowInMs, throttleLimitOfMessages);

        this.throttleWindowInMs = throttleWindowInMs;
        this.throttleLimitOfMessages = throttleLimitOfMessages;
        return this;
    }

    public static void validateMessageThrottleOptions(final int throttleWindowInMs, final int throttleLimitOfMessages)
    {
        if (throttleWindowInMs < 1)
        {
            throw new IllegalArgumentException(
                "Unable to configure message throttle, throttleWindowInMs must be >= 1 but is " + throttleWindowInMs);
        }

        if (throttleLimitOfMessages < 1)
        {
            throw new IllegalArgumentException(
                "Unable to configure message throttle, throttleLimitOfMessages must be >= 1 but is " +
                    throttleLimitOfMessages);
        }
    }

    /**
     * Sets the throttle business reject reason used on business message reject when session throttling limits are
     * reached.
     *
     * @param throttleBusinessRejectReason  business reject reason used.
     * @return this
     */
    public EngineConfiguration throttleBusinessRejectReason(final int throttleBusinessRejectReason)
    {
        this.throttleBusinessRejectReason = throttleBusinessRejectReason;
        return this;
    }

    /**
     * Sets the maximum number of resend requests per session that Artio will process concurrently. Once the maximum is
     * hit further FIX resend requests will be ignored and an Exception will be logged noting the event. Note
     * this is a per-session parameter - ie the number of ResendRequests that will be queued for processing.
     *
     * @param maxConcurrentSessionReplays the maximum number of resend requests per session that Artio will enqueue
     *                                    before rejecting anymore.
     * @return this
     */
    public EngineConfiguration maxConcurrentSessionReplays(final int maxConcurrentSessionReplays)
    {
        this.maxConcurrentSessionReplays = maxConcurrentSessionReplays;
        return this;
    }

    /**
     * Sets the initial sequenceIndex for the new session.
     * Doesnt affects existing session.
     *
     * @param initialSequenceIndex initial sequence index
     * @return this
     */
    public EngineConfiguration initialSequenceIndex(final int initialSequenceIndex)
    {
        this.initialSequenceIndex = initialSequenceIndex;
        return this;
    }

    public EngineConfiguration replayPositionBufferSize(final int replayPositionBufferSize)
    {
        this.replayPositionBufferSize = replayPositionBufferSize;
        return this;
    }

    /**
     * Sets the timeout for detecting duplicate engines. Artio throws an exception on startup if it
     * detects another Artio process trying to use the same directory. It does this by checking whether
     * files have been updated within a certain timeout - that is configured using this method.
     *
     * @param duplicateEngineTimeoutInMs the timeout for detecting duplicate engines.
     * @return this
     * @see EngineConfiguration#errorIfDuplicateEngineDetected(boolean)
     */
    public EngineConfiguration duplicateEngineTimeoutInMs(final long duplicateEngineTimeoutInMs)
    {
        this.duplicateEngineTimeoutInMs = duplicateEngineTimeoutInMs;
        return this;
    }

    /**
     * Enables or disables the detection startup duplicate engine detection. If Artio detects a duplicate
     * Engine then it will throw an exception on startup.
     *
     * @param errorIfDuplicateEngineDetected true to enable duplicate engine detection or false to disable it.
     * @return this
     * @see EngineConfiguration#duplicateEngineTimeoutInMs(long)
     */
    public EngineConfiguration errorIfDuplicateEngineDetected(final boolean errorIfDuplicateEngineDetected)
    {
        this.errorIfDuplicateEngineDetected = errorIfDuplicateEngineDetected;
        return this;
    }

    /**
     * Sets the cancel on disconnect timeout handler for FIX sessions. This is invoked when a cancel on disconnect
     * event occurs.
     *
     * You can see <a href="https://github.com/artiofix/artio/wiki/Cancel-On-Disconnect-Notification">the wiki</a>
     * for more details around Cancel on disconnect support.
     *
     * @param cancelOnDisconnectTimeoutHandler the handler to be invoked when a cancel on disconnect event occurs.
     * @return this
     * @see #fixPCancelOnDisconnectTimeoutHandler(FixPCancelOnDisconnectTimeoutHandler)
     */
    public EngineConfiguration cancelOnDisconnectTimeoutHandler(
        final CancelOnDisconnectTimeoutHandler cancelOnDisconnectTimeoutHandler)
    {
        this.cancelOnDisconnectTimeoutHandler = cancelOnDisconnectTimeoutHandler;
        return this;
    }

    /**
     * Sets the cancel on disconnect timeout handler for FIXP connections. This is invoked when a cancel on disconnect
     * event occurs.
     *
     * You can see <a href="https://github.com/artiofix/artio/wiki/Cancel-On-Disconnect-Notification">the wiki</a>
     * for more details around Cancel on disconnect support.
     *
     * @param fixPCancelOnDisconnectTimeoutHandler the handler to be invoked when a cancel on disconnect event occurs.
     * @return this
     * @see #cancelOnDisconnectTimeoutHandler(CancelOnDisconnectTimeoutHandler)
     */
    public EngineConfiguration fixPCancelOnDisconnectTimeoutHandler(
        final FixPCancelOnDisconnectTimeoutHandler fixPCancelOnDisconnectTimeoutHandler)
    {
        this.fixPCancelOnDisconnectTimeoutHandler = fixPCancelOnDisconnectTimeoutHandler;
        return this;
    }

    /**
     * Set the stream id from an admin API to a FIX Engine.
     *
     * @param inboundAdminStream the stream id from an admin API to a FIX Engine.
     * @return this
     */
    public EngineConfiguration inboundAdminStream(final int inboundAdminStream)
    {
        this.inboundAdminStream = inboundAdminStream;
        return this;
    }

    /**
     * Set the stream id from a FIX Engine to an admin API.
     *
     * @param outboundAdminStream the stream id from a FIX Engine to an admin API.
     * @return this
     */
    public EngineConfiguration outboundAdminStream(final int outboundAdminStream)
    {
        this.outboundAdminStream = outboundAdminStream;
        return this;
    }

    /**
     * Sets the interval that the time index, used for optimizing the {@link FixArchiveScanner}.
     *
     * Larger intervals reduce time index disk space consumption, smaller intervals improve time based archive scans.
     *
     * @param timeIndexReplayFlushIntervalInNs the interval before a record is written for the time index.
     * @return this
     */
    public EngineConfiguration timeIndexReplayFlushIntervalInNs(final long timeIndexReplayFlushIntervalInNs)
    {
        this.timeIndexReplayFlushIntervalInNs = timeIndexReplayFlushIntervalInNs;
        return this;
    }

    /**
     * Allows disabling of the checksum calculation and validation of index files. Note: this does not affect the
     * checksum calculation for AeronArchiver - only artio itself.
     *
     * @param indexChecksumEnabled true to enable, false to disable
     * @return this
     */
    public EngineConfiguration indexChecksumEnabled(final boolean indexChecksumEnabled)
    {
        this.indexChecksumEnabled = indexChecksumEnabled;
        return this;
    }

    /**
     * Sets the message handler for outbound messages to be passed to when reproduction mode is enabled.
     *
     * See {@link #reproduceInbound(long, long)} in order to enable inbound reproduction.
     *
     * @param reproductionMessageHandler the message handler
     * @return this
     */
    public EngineConfiguration reproductionMessageHandler(
        final ReproductionMessageHandler reproductionMessageHandler)
    {
        this.reproductionMessageHandler = reproductionMessageHandler;
        return this;
    }

    /**
     * Enable inbound reproduction mode for the Engine.
     *
     * Inbound reproduction mode needs to be started using: {@link FixEngine#startReproduction()}. In order to use this
     * with libraries then libraries must have their
     * {@link uk.co.real_logic.artio.library.LibraryConfiguration#reproduceInbound(long, long)} mode enabled.
     *
     * @param startInNs the start time to reproduce from.
     * @param endInNs the end time to reproduce until.
     * @return this
     */
    public EngineConfiguration reproduceInbound(
        final long startInNs, final long endInNs)
    {
        final ReproductionClock clock = new ReproductionClock(startInNs);
        epochNanoClock(clock);
        this.reproductionConfiguration = new EngineReproductionConfiguration(
            startInNs, endInNs, clock);
        writeReproductionLog(false);
        return this;
    }

    /**
     * Set whether writing the reproduction log is enabled or disabled. Disabled by default.
     *
     * This logs additional events on the {@link #reproductionLogStream(int)} in order to enable a more accurate
     * reproduction of events. For example: at what point back-pressure happens. These events are not needed in order
     * to perform an inbound reproduction: they just make the inbound reproduction more accurate.
     *
     * @param writeReproductionLog true to enable the reproduction log
     * @return this
     */
    public EngineConfiguration writeReproductionLog(final boolean writeReproductionLog)
    {
        this.writeReproductionLog = writeReproductionLog;
        return this;
    }

    /**
     * Sets the Aeron stream id for the reproduction event stream. The Aeron channel used in conjunction with
     * this stream is {@link io.aeron.CommonContext#IPC_CHANNEL}.
     *
     * This is unused unless {@link #writeReproductionLog(boolean)} is set to true.
     *
     * @param reproductionLogStream the Aeron stream id for the reproduction event stream.
     * @return this
     */
    public EngineConfiguration reproductionLogStream(final int reproductionLogStream)
    {
        this.reproductionLogStream = reproductionLogStream;
        return this;
    }

    /**
     * Sets the Aeron stream id for replaying the archive log when running a reproduction. The Aeron channel used in
     * conjunction with this stream is {@link io.aeron.CommonContext#IPC_CHANNEL}.
     *
     * This is unused unless {@link #reproduceInbound(long, long)} is enabled.
     *
     * @param reproductionReplayStream the Aeron stream id for the reproduction replay stream.
     * @return this
     */
    public EngineConfiguration reproductionReplayStream(final int reproductionReplayStream)
    {
        this.reproductionReplayStream = reproductionReplayStream;
        return this;
    }

    /**
     * Sets the default option for accepted sessions in the case that no cancel on disconnect option is provided by the
     * initiator on the logon message. The default value for this field is
     * {@link CancelOnDisconnectOption#DO_NOT_CANCEL_ON_DISCONNECT_OR_LOGOUT}.
     *
     * @param cancelOnDisconnectOption the cancel on disconnect option to use if none is provided by the initiator.
     * @return this
     */
    public EngineConfiguration cancelOnDisconnectOption(final CancelOnDisconnectOption cancelOnDisconnectOption)
    {
        this.cancelOnDisconnectOption = cancelOnDisconnectOption;
        return this;
    }

    /**
     * Sets the default cancel on disconnection timeout window for accepted sessions in the case that none is provided
     * by the initiator on the logon message. This is only used when the resolved cancel on disconnect option is not
     * {@link CancelOnDisconnectOption#DO_NOT_CANCEL_ON_DISCONNECT_OR_LOGOUT}. The default value for this field is
     * {@link #DEFAULT_CANCEL_ON_DISCONNECT_TIMEOUT_WINDOW_IN_MS}.
     *
     * @param cancelOnDisconnectTimeoutWindowInMs the cancel on disconnect timeout window to use if none is provided by
     *                                            the initiator.
     * @return this
     */
    public EngineConfiguration cancelOnDisconnectTimeoutWindowInMs(final int cancelOnDisconnectTimeoutWindowInMs)
    {
        this.cancelOnDisconnectTimeoutWindowInMs = cancelOnDisconnectTimeoutWindowInMs;
        return this;
    }

    /**
     * Sets the initial connectionId to start with.
     *
     * @param initialConnectionId initial connection id
     * @return this
     */
    public EngineConfiguration initialConnectionId(final long initialConnectionId)
    {
        this.initialConnectionId = initialConnectionId;
        return this;
    }

    /**
     * Set a threshold for the framer work cycle time which when exceeded it will increment the
     * framer cycle time exceeded count.
     *
     * @param framerCycleThresholdNs value in nanoseconds. The value 0 will disable duty cycle tracking on the framer.
     * @return this for fluent API.
     */
    public EngineConfiguration framerCycleThresholdNs(final long framerCycleThresholdNs)
    {
        this.framerCycleThresholdNs = framerCycleThresholdNs;
        return this;
    }

    /**
     * Set a threshold for the indexer work cycle time which when exceeded it will increment the
     * indexer cycle time exceeded count.
     *
     * @param indexerCycleThresholdNs value in nanoseconds. The value 0 will disable duty cycle tracking on the indexer.
     * @return this for fluent API.
     */
    public EngineConfiguration indexerCycleThresholdNs(final long indexerCycleThresholdNs)
    {
        this.indexerCycleThresholdNs = indexerCycleThresholdNs;
        return this;
    }

    // ---------------------
    // END SETTERS
    // ---------------------

    // ------------------------
    // BEGIN INHERITED SETTERS
    // ------------------------

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration sendingTimeWindowInMs(final long sendingTimeWindowInMs)
    {
        super.sendingTimeWindowInMs(sendingTimeWindowInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration defaultHeartbeatIntervalInS(final int value)
    {
        super.defaultHeartbeatIntervalInS(value);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration forcedHeartbeatIntervalInS(final int value)
    {
        super.forcedHeartbeatIntervalInS(value);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CommonConfiguration disableHeartbeatRepliesToTestRequests(
        final boolean disableHeartbeatRepliesToTestRequests)
    {
        return super.disableHeartbeatRepliesToTestRequests(disableHeartbeatRepliesToTestRequests);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration sessionIdStrategy(final SessionIdStrategy sessionIdStrategy)
    {
        super.sessionIdStrategy(sessionIdStrategy);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration sessionCustomisationStrategy(
        final SessionCustomisationStrategy sessionCustomisationStrategy)
    {
        super.sessionCustomisationStrategy(sessionCustomisationStrategy);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration messageValidationStrategy(final MessageValidationStrategy messageValidationStrategy)
    {
        super.messageValidationStrategy(messageValidationStrategy);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration reasonableTransmissionTimeInMs(final long reasonableTransmissionTimeInMs)
    {
        super.reasonableTransmissionTimeInMs(reasonableTransmissionTimeInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration monitoringBuffersLength(final Integer monitoringBuffersLength)
    {
        super.monitoringBuffersLength(monitoringBuffersLength);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration monitoringFile(final String monitoringFile)
    {
        super.monitoringFile(monitoringFile);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @SuppressWarnings("Deprecated")
    @Deprecated
    public EngineConfiguration printErrorMessages(final boolean printErrorMessages)
    {
        super.printErrorMessages(printErrorMessages);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @SuppressWarnings("Deprecated")
    @Deprecated
    public EngineConfiguration customErrorConsumer(final ErrorConsumer customErrorConsumer)
    {
        super.customErrorConsumer(customErrorConsumer);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration errorHandlerFactory(final ErrorHandlerFactory errorHandlerFactory)
    {
        super.errorHandlerFactory(errorHandlerFactory);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration monitoringAgentFactory(final MonitoringAgentFactory monitoringAgentFactory)
    {
        super.monitoringAgentFactory(monitoringAgentFactory);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration monitoringThreadIdleStrategy(final IdleStrategy errorPrinterIdleStrategy)
    {
        super.monitoringThreadIdleStrategy(errorPrinterIdleStrategy);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration replyTimeoutInMs(final long replyTimeoutInMs)
    {
        super.replyTimeoutInMs(replyTimeoutInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration inboundMaxClaimAttempts(final int inboundMaxClaimAttempts)
    {
        super.inboundMaxClaimAttempts(inboundMaxClaimAttempts);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration outboundMaxClaimAttempts(final int outboundMaxClaimAttempts)
    {
        super.outboundMaxClaimAttempts(outboundMaxClaimAttempts);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration sessionBufferSize(final int bufferSize)
    {
        super.sessionBufferSize(bufferSize);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration histogramPollPeriodInMs(final long histogramPollPeriodInMs)
    {
        super.histogramPollPeriodInMs(histogramPollPeriodInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration histogramLoggingFile(final String histogramLoggingFile)
    {
        super.histogramLoggingFile(histogramLoggingFile);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration histogramHandler(final HistogramHandler histogramHandler)
    {
        super.histogramHandler(histogramHandler);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration agentNamePrefix(final String agentNamePrefix)
    {
        super.agentNamePrefix(agentNamePrefix);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration printAeronStreamIdentifiers(final boolean printAeronStreamIdentifiers)
    {
        super.printAeronStreamIdentifiers(printAeronStreamIdentifiers);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration epochNanoClock(final EpochNanoClock epochNanoClock)
    {
        super.epochNanoClock(epochNanoClock);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration inboundLibraryStream(final int inboundLibraryStream)
    {
        super.inboundLibraryStream(inboundLibraryStream);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration outboundLibraryStream(final int outboundLibraryStream)
    {
        super.outboundLibraryStream(outboundLibraryStream);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration threadFactory(final ThreadFactory threadFactory)
    {
        super.threadFactory(threadFactory);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration validateCompIdsOnEveryMessage(final boolean validateCompIdsOnEveryMessage)
    {
        super.validateCompIdsOnEveryMessage(validateCompIdsOnEveryMessage);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration validateTimeStrictly(final boolean validateTimeStrictly)
    {
        super.validateTimeStrictly(validateTimeStrictly);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration sessionEpochFractionFormat(final EpochFractionFormat sessionEpochFractionFormat)
    {
        super.sessionEpochFractionFormat(sessionEpochFractionFormat);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration maxFixPKeepaliveTimeoutInMs(final long maxFixPKeepaliveTimeoutInMs)
    {
        super.maxFixPKeepaliveTimeoutInMs(maxFixPKeepaliveTimeoutInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration minFixPKeepaliveTimeoutInMs(final long minFixPKeepaliveTimeoutInMs)
    {
        super.minFixPKeepaliveTimeoutInMs(minFixPKeepaliveTimeoutInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration acceptorFixPKeepaliveTimeoutInMs(final long acceptorFixPKeepaliveTimeoutInMs)
    {
        super.acceptorFixPKeepaliveTimeoutInMs(acceptorFixPKeepaliveTimeoutInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration noEstablishFixPTimeoutInMs(final long noEstablishFixPTimeoutInMs)
    {
        super.noEstablishFixPTimeoutInMs(noEstablishFixPTimeoutInMs);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration fixPAcceptedSessionMaxRetransmissionRange(
        final int fixPAcceptedSessionMaxRetransmissionRange)
    {
        super.fixPAcceptedSessionMaxRetransmissionRange(fixPAcceptedSessionMaxRetransmissionRange);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration resendRequestController(final ResendRequestController resendRequestController)
    {
        super.resendRequestController(resendRequestController);
        return this;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public EngineConfiguration gatewayId(final long gatewayId)
    {
        super.gatewayId(gatewayId);
        return this;
    }

    // ------------------------
    // END INHERITED SETTERS
    // ------------------------

    // ---------------------
    // BEGIN GETTERS
    // ---------------------

    /**
     * See {@link #cancelOnDisconnectTimeoutHandler(CancelOnDisconnectTimeoutHandler)} for details.
     *
     * @return the cancel on disconnect timeout handler
     */
    public CancelOnDisconnectTimeoutHandler cancelOnDisconnectTimeoutHandler()
    {
        return cancelOnDisconnectTimeoutHandler;
    }

    /**
     * See {@link #fixPCancelOnDisconnectTimeoutHandler(FixPCancelOnDisconnectTimeoutHandler)} for details.
     *
     * @return the FIXP cancel on disconnect timeout handler
     */
    public FixPCancelOnDisconnectTimeoutHandler fixPCancelOnDisconnectTimeoutHandler()
    {
        return fixPCancelOnDisconnectTimeoutHandler;
    }

    /**
     * See {@link #receiverBufferSize(int)} for details.
     *
     * @return the receiver buffer size
     */
    public int receiverBufferSize()
    {
        return receiverBufferSize;
    }

    /**
     * See {@link #receiverSocketBufferSize(int)} for details.
     *
     * @return the receiver socket buffer size
     */
    public int receiverSocketBufferSize()
    {
        return receiverSocketBufferSize;
    }

    public int senderSocketBufferSize()
    {
        return senderSocketBufferSize;
    }

    public boolean hasBindAddress()
    {
        return host != null;
    }

    public InetSocketAddress bindAddress()
    {
        return new InetSocketAddress(host, port);
    }

    public boolean bindAtStartup()
    {
        return this.bindAtStartup;
    }

    public String logFileDir()
    {
        return logFileDir;
    }

    public int replayIndexFileRecordCapacity()
    {
        return replayIndexFileRecordCapacity;
    }

    public int replayIndexSegmentRecordCapacity()
    {
        return replayIndexSegmentRecordCapacity;
    }

    public int loggerCacheSetSize()
    {
        return loggerCacheSetSize;
    }

    public int loggerCacheNumSets()
    {
        return loggerCacheNumSets;
    }

    public boolean logInboundMessages()
    {
        return logInboundMessages;
    }

    public boolean logOutboundMessages()
    {
        return logOutboundMessages;
    }

    public boolean printStartupWarnings()
    {
        return printStartupWarnings;
    }

    boolean logAnyMessages()
    {
        return logInboundMessages || logOutboundMessages;
    }

    public boolean isReproductionEnabled()
    {
        return reproductionConfiguration != null;
    }

    public ReproductionMessageHandler reproductionMessageHandler()
    {
        return reproductionMessageHandler;
    }

    boolean requiresAeronArchive()
    {
        return logAnyMessages() || isReproductionEnabled();
    }

    public boolean canReplayInbound()
    {
        return logInboundMessages() || isReproductionEnabled();
    }

    public boolean logAllMessages()
    {
        return logInboundMessages && logOutboundMessages;
    }

    public IdleStrategy framerIdleStrategy()
    {
        return framerIdleStrategy;
    }

    public IdleStrategy archiverIdleStrategy()
    {
        return archiverIdleStrategy;
    }

    public int outboundLibraryFragmentLimit()
    {
        return outboundLibraryFragmentLimit;
    }

    public int replayFragmentLimit()
    {
        return replayFragmentLimit;
    }

    public int inboundBytesReceivedLimit()
    {
        return inboundBytesReceivedLimit;
    }

    public MappedFile sentSequenceNumberIndex()
    {
        return sentSequenceNumberIndex;
    }

    public AtomicBuffer sentSequenceNumberBuffer()
    {
        return sentSequenceNumberBuffer;
    }

    public MappedFile receivedSequenceNumberIndex()
    {
        return receivedSequenceNumberIndex;
    }

    public AtomicBuffer receivedSequenceNumberBuffer()
    {
        return receivedSequenceNumberBuffer;
    }

    public MappedFile sessionIdBuffer()
    {
        return sessionIdBuffer;
    }

    public MappedFile fixPIdBuffer()
    {
        if (fixPBuffer == null)
        {
            fixPBuffer = mapFile(DEFAULT_FIXP_ID_FILE, sessionIdBufferSize);
        }
        return fixPBuffer;
    }

    /**
     * Gets the SessionIdGenerator used for generating unique session identifiers.
     * If not explicitly set, returns a default IncrementalSessionIdGenerator.
     *
     * @return the session ID generator
     */
    public SessionIdGenerator sessionIdGenerator()
    {
        return sessionIdGenerator;
    }

    /**
     * Sets a custom SessionIdGenerator for generating session identifiers.
     * This allows for distributed session ID generation strategies like Snowflake IDs.
     *
     * @param sessionIdGenerator the session ID generator to use
     * @return this configuration for method chaining
     */
    public EngineConfiguration sessionIdGenerator(final SessionIdGenerator sessionIdGenerator)
    {
        this.sessionIdGenerator = sessionIdGenerator;
        return this;
    }

    public Set<String> gapfillOnReplayMessageTypes()
    {
        return gapfillOnReplayMessageTypes;
    }

    public IntHashSet gapfillOnRetransmitILinkTemplateIds()
    {
        return gapfillOnRetransmitILinkTemplateIds;
    }

    public int senderMaxBytesInBuffer()
    {
        return senderMaxBytesInBuffer;
    }

    public int noLogonDisconnectTimeoutInMs()
    {
        return noLogonDisconnectTimeoutInMs;
    }

    public SessionPersistenceStrategy sessionPersistenceStrategy()
    {
        return sessionPersistenceStrategy;
    }

    public EngineScheduler scheduler()
    {
        return scheduler;
    }

    public long slowConsumerTimeoutInMs()
    {
        return slowConsumerTimeoutInMs;
    }

    public ReplayHandler replayHandler()
    {
        return replayHandler;
    }

    public FixPRetransmitHandler fixPRetransmitHandler()
    {
        return fixPRetransmitHandler;
    }

    public InitialAcceptedSessionOwner initialAcceptedSessionOwner()
    {
        return initialAcceptedSessionOwner;
    }

    public AuthenticationStrategy authenticationStrategy()
    {
        return authenticationStrategy;
    }

    public FixPAuthenticationStrategy fixPAuthenticationStrategy()
    {
        return fixPAuthenticationStrategy;
    }

    public long indexFileStateFlushTimeoutInMs()
    {
        return indexFileStateFlushTimeoutInMs;
    }

    public FixDictionary acceptorfixDictionary()
    {
        return acceptorfixDictionary;
    }

    public Map<String, FixDictionary> acceptorFixDictionaryOverrides()
    {
        return acceptorFixDictionaryOverrides;
    }

    public boolean deleteLogFileDirOnStart()
    {
        return deleteLogFileDirOnStart;
    }

    public long authenticationTimeoutInMs()
    {
        return authenticationTimeoutInMs;
    }

    public int initialSequenceIndex()
    {
        return initialSequenceIndex;
    }

    public int maxConcurrentSessionReplays()
    {
        return maxConcurrentSessionReplays;
    }

    public int replayPositionBufferSize()
    {
        return replayPositionBufferSize;
    }

    public long duplicateEngineTimeoutInMs()
    {
        return duplicateEngineTimeoutInMs;
    }

    public boolean errorIfDuplicateEngineDetected()
    {
        return errorIfDuplicateEngineDetected;
    }

    public boolean acceptsFixP()
    {
        return acceptorFixPProtocol != null;
    }

    public FixPProtocolType supportedFixPProtocolType()
    {
        return acceptsFixP() ? acceptorFixPProtocol : ILINK_3;
    }

    public AeronArchive.Context aeronArchiveContext()
    {
        return archiveContext;
    }

    public Aeron.Context aeronContextClone()
    {
        return aeronContextClone;
    }

    public AeronArchive.Context archiveContextClone()
    {
        return archiveContextClone;
    }

    public int outboundReplayStream()
    {
        return outboundReplayStream;
    }

    public int archiveReplayStream()
    {
        return archiveReplayStream;
    }

    public boolean acceptedSessionClosedResendInterval()
    {
        return acceptedSessionClosedResendInterval;
    }

    public int acceptedSessionResendRequestChunkSize()
    {
        return acceptedSessionResendRequestChunkSize;
    }

    public boolean acceptedSessionSendRedundantResendRequests()
    {
        return acceptedSessionSendRedundantResendRequests;
    }

    public boolean acceptedEnableLastMsgSeqNumProcessed()
    {
        return acceptedEnableLastMsgSeqNumProcessed;
    }

    public MessageTimingHandler messageTimingHandler()
    {
        return messageTimingHandler;
    }

    public int inboundAdminStream()
    {
        return inboundAdminStream;
    }

    public int outboundAdminStream()
    {
        return outboundAdminStream;
    }

    public int throttleWindowInMs()
    {
        return throttleWindowInMs;
    }

    public int throttleLimitOfMessages()
    {
        return throttleLimitOfMessages;
    }

    public int throttleBusinessRejectReason()
    {
        return throttleBusinessRejectReason;
    }

    public long timeIndexReplayFlushIntervalInNs()
    {
        return timeIndexReplayFlushIntervalInNs;
    }

    public CancelOnDisconnectOption cancelOnDisconnectOption()
    {
        return cancelOnDisconnectOption;
    }

    public int cancelOnDisconnectTimeoutWindowInMs()
    {
        return cancelOnDisconnectTimeoutWindowInMs;
    }

    public long initialConnectionId()
    {
        return initialConnectionId;
    }

    public long framerCycleThresholdNs()
    {
        return framerCycleThresholdNs;
    }

    public long indexerCycleThresholdNs()
    {
        return indexerCycleThresholdNs;
    }

    public boolean indexChecksumEnabled()
    {
        return indexChecksumEnabled;
    }

    public EngineReproductionConfiguration reproductionConfiguration()
    {
        return reproductionConfiguration;
    }

    public boolean writeReproductionLog()
    {
        return writeReproductionLog;
    }

    public int reproductionLogStream()
    {
        return reproductionLogStream;
    }

    public int reproductionReplayStream()
    {
        return reproductionReplayStream;
    }

    // ---------------------
    // END GETTERS
    // ---------------------

    @SuppressWarnings("methodLength")
    public EngineConfiguration conclude()
    {
        super.conclude("engine");

        if (isReproductionEnabled())
        {
            if (reproductionConfiguration.clock() != epochNanoClock())
            {
                throw new IllegalArgumentException("Do no set the nano clock when using reproduction mode");
            }

            if (writeReproductionLog())
            {
                throw new IllegalArgumentException(
                    "Do not set writeReproductionLog(true) when using reproduction mode");
            }

            bindAtStartup(false);
        }

        if (libraryAeronChannel() == null)
        {
            throw new IllegalArgumentException("Missing required configuration: library aeron channel");
        }

        if (bindAtStartup() && !hasBindAddress())
        {
            throw new IllegalArgumentException("If you're setting EngineConfiguration.bindAtStartup() then you must " +
                "also specify an address to bind to using EngineConfiguration.bindTo(host,port)");
        }

        if (receiverBufferSize() < sessionBufferSize())
        {
            throw new IllegalArgumentException(String.format(
                "You cannot set the receiverBufferSize(%d) < sessionBufferSize(%d)." +
                    "this would allow you to encode messages that are larger than you can read.",
                receiverBufferSize(),
                sessionBufferSize()));
        }

        if (acceptsFixP() && !logAllMessages())
        {
            throw new IllegalArgumentException("FIXP acceptor is not supported without logging messages");
        }

        if (deleteLogFileDirOnStart())
        {
            final File logFileDir = new File(logFileDir());
            if (logFileDir.exists())
            {
                IoUtil.delete(logFileDir, false);
            }
        }

        if (sentSequenceNumberIndex() == null)
        {
            sentSequenceNumberIndex = mapFile(DEFAULT_SEQUENCE_NUMBERS_SENT_FILE, sequenceNumberIndexSize);
        }

        if (sentSequenceNumberBuffer() == null)
        {
            // TODO (40619): Potential Issue...
            sentSequenceNumberBuffer = checkAligned(new UnsafeBuffer(
                BufferUtil.allocateDirectAligned(sequenceNumberIndexSize, AtomicBuffer.ALIGNMENT)));
        }

        if (receivedSequenceNumberIndex() == null)
        {
            receivedSequenceNumberIndex = mapFile(DEFAULT_SEQUENCE_NUMBERS_RECEIVED_FILE, sequenceNumberIndexSize);
        }

        if (receivedSequenceNumberBuffer() == null)
        {
            receivedSequenceNumberBuffer = checkAligned(new UnsafeBuffer(
                BufferUtil.allocateDirectAligned(sequenceNumberIndexSize, AtomicBuffer.ALIGNMENT)));
        }

        if (sessionIdBuffer() == null)
        {
            sessionIdBuffer = mapFile(DEFAULT_SESSION_ID_FILE, sessionIdBufferSize);
        }

        if (sessionPersistenceStrategy() == null)
        {
            sessionPersistenceStrategy(alwaysTransient());
        }

        if (lookupDefaultAcceptorfixDictionary && acceptorfixDictionary() == null)
        {
            acceptorfixDictionary(FixDictionary.findDefault());
        }

        if (sessionIdGenerator == null)
        {
            sessionIdGenerator = new IncrementalSessionIdGenerator();
        }

        if (Strings.isEmpty(aeronContext().clientName()))
        {
            aeronContext().clientName("fix-library-" + gatewayId() + "-" + ENGINE_LIBRARY_ID);
        }

        if (Strings.isEmpty(archiveContext.clientName()))
        {
            archiveContext.clientName("fix-library-" + gatewayId() + "-" + ENGINE_LIBRARY_ID);
        }

        aeronContextClone = aeronContext().clone();
        archiveContextClone = archiveContext.clone();

        if (CommonContext.shouldPrintConfigurationOnStart(properties))
        {
            System.out.println(this);
        }

        return this;
    }

    private MappedFile mapFile(final String file, final int size)
    {
        return MappedFile.map(logFileDir() + File.separator + file, size);
    }

    public String libraryAeronChannel()
    {
        return libraryAeronChannel;
    }

    public TcpChannelSupplier channelSupplier()
    {
        return channelSupplierFactory.apply(this);
    }

    public boolean isRelevantStreamId(final int streamId)
    {
        return (streamId == outboundLibraryStream() && logOutboundMessages()) ||
            (streamId == inboundLibraryStream() && logInboundMessages());
    }

    @Override
    public void close()
    {
        CloseHelper.close(sentSequenceNumberIndex);
        CloseHelper.close(receivedSequenceNumberIndex);
        CloseHelper.close(sessionIdBuffer);
        CloseHelper.close(fixPBuffer);
    }

    @Override
    public String toString()
    {
        return "EngineConfiguration" +
            "\n{" +
            "\n    host='" + host + '\'' +
            "\n    port=" + port +
            "\n    replayIndexFileRecordCapacity=" + replayIndexFileRecordCapacity +
            "\n    replayIndexSegmentRecordCapacity=" + replayIndexSegmentRecordCapacity +
            "\n    logFileDir='" + logFileDir + '\'' +
            "\n    loggerCacheNumSets=" + loggerCacheNumSets +
            "\n    loggerCacheSetSize=" + loggerCacheSetSize +
            "\n    logInboundMessages=" + logInboundMessages +
            "\n    logOutboundMessages=" + logOutboundMessages +
            "\n    printStartupWarnings=" + printStartupWarnings +
            "\n    framerIdleStrategy=" + framerIdleStrategy +
            "\n    archiverIdleStrategy=" + archiverIdleStrategy +
            "\n    sentSequenceNumberBuffer=" + sentSequenceNumberBuffer +
            "\n    receivedSequenceNumberBuffer=" + receivedSequenceNumberBuffer +
            "\n    sentSequenceNumberIndex=" + sentSequenceNumberIndex +
            "\n    receivedSequenceNumberIndex=" + receivedSequenceNumberIndex +
            "\n    sessionIdBuffer=" + sessionIdBuffer +
            "\n    fixPBuffer=" + fixPBuffer +
            "\n    sessionIdGenerator=" + sessionIdGenerator +
            "\n    gapfillOnReplayMessageTypes=" + gapfillOnReplayMessageTypes +
            "\n    gapfillOnRetransmitILinkTemplateIds=" + gapfillOnRetransmitILinkTemplateIds +
            "\n    archiveContext=" + archiveContext +
            "\n    archiveContextClone=" + archiveContextClone +
            "\n    aeronContextClone=" + aeronContextClone +
            "\n    outboundLibraryFragmentLimit=" + outboundLibraryFragmentLimit +
            "\n    replayFragmentLimit=" + replayFragmentLimit +
            "\n    inboundBytesReceivedLimit=" + inboundBytesReceivedLimit +
            "\n    receiverBufferSize=" + receiverBufferSize +
            "\n    receiverSocketBufferSize=" + receiverSocketBufferSize +
            "\n    senderSocketBufferSize=" + senderSocketBufferSize +
            "\n    sequenceNumberIndexSize=" + sequenceNumberIndexSize +
            "\n    sessionIdBufferSize=" + sessionIdBufferSize +
            "\n    senderMaxBytesInBuffer=" + senderMaxBytesInBuffer +
            "\n    noLogonDisconnectTimeoutInMs=" + noLogonDisconnectTimeoutInMs +
            "\n    indexChecksumEnabled=" + indexChecksumEnabled +
            "\n    libraryAeronChannel='" + libraryAeronChannel + '\'' +
            "\n    channelSupplierFactory=" + channelSupplierFactory +
            "\n    sessionPersistenceStrategy=" + sessionPersistenceStrategy +
            "\n    slowConsumerTimeoutInMs=" + slowConsumerTimeoutInMs +
            "\n    scheduler=" + scheduler +
            "\n    replayHandler=" + replayHandler +
            "\n    fixPRetransmitHandler=" + fixPRetransmitHandler +
            "\n    outboundReplayStream=" + outboundReplayStream +
            "\n    archiveReplayStream=" + archiveReplayStream +
            "\n    reproductionLogStream=" + reproductionLogStream +
            "\n    reproductionReplayStream=" + reproductionReplayStream +
            "\n    acceptedSessionClosedResendInterval=" + acceptedSessionClosedResendInterval +
            "\n    acceptedSessionResendRequestChunkSize=" + acceptedSessionResendRequestChunkSize +
            "\n    acceptedSessionSendRedundantResendRequests=" + acceptedSessionSendRedundantResendRequests +
            "\n    acceptedEnableLastMsgSeqNumProcessed=" + acceptedEnableLastMsgSeqNumProcessed +
            "\n    initialAcceptedSessionOwner=" + initialAcceptedSessionOwner +
            "\n    authenticationStrategy=" + authenticationStrategy +
            "\n    fixPAuthenticationStrategy=" + fixPAuthenticationStrategy +
            "\n    indexFileStateFlushTimeoutInMs=" + indexFileStateFlushTimeoutInMs +
            "\n    acceptorfixDictionary=" + acceptorfixDictionary +
            "\n    lookupDefaultAcceptorfixDictionary=" + lookupDefaultAcceptorfixDictionary +
            "\n    acceptorFixDictionaryOverrides=" + acceptorFixDictionaryOverrides +
            "\n    deleteLogFileDirOnStart=" + deleteLogFileDirOnStart +
            "\n    authenticationTimeoutInMs=" + authenticationTimeoutInMs +
            "\n    bindAtStartup=" + bindAtStartup +
            "\n    initialSequenceIndex=" + initialSequenceIndex +
            "\n    messageTimingHandler=" + messageTimingHandler +
            "\n    maxConcurrentSessionReplays=" + maxConcurrentSessionReplays +
            "\n    replayPositionBufferSize=" + replayPositionBufferSize +
            "\n    duplicateEngineTimeoutInMs=" + duplicateEngineTimeoutInMs +
            "\n    errorIfDuplicateEngineDetected=" + errorIfDuplicateEngineDetected +
            "\n    inboundAdminStream=" + inboundAdminStream +
            "\n    outboundAdminStream=" + outboundAdminStream +
            "\n    acceptorFixPProtocol=" + acceptorFixPProtocol +
            "\n    cancelOnDisconnectTimeoutHandler=" + cancelOnDisconnectTimeoutHandler +
            "\n    fixPCancelOnDisconnectTimeoutHandler=" + fixPCancelOnDisconnectTimeoutHandler +
            "\n    throttleWindowInMs=" + throttleWindowInMs +
            "\n    throttleLimitOfMessages=" + throttleLimitOfMessages +
            "\n    throttleBusinessRejectReason=" + throttleBusinessRejectReason +
            "\n    timeIndexReplayFlushIntervalInNs=" + timeIndexReplayFlushIntervalInNs +
            "\n    cancelOnDisconnectOption=" + cancelOnDisconnectOption +
            "\n    cancelOnDisconnectTimeoutWindowInMs=" + cancelOnDisconnectTimeoutWindowInMs +
            "\n    initialConnectionId=" + initialConnectionId +
            "\n    framerCycleThresholdNs=" + framerCycleThresholdNs +
            "\n    indexerCycleThresholdNs=" + indexerCycleThresholdNs +
            "\n    reproductionConfiguration=" + reproductionConfiguration +
            "\n    reproductionMessageHandler=" + reproductionMessageHandler +
            "\n    writeReproductionLog=" + writeReproductionLog +
            "\n}" +
            "\nEngineConfiguration." + super.toString();
    }
}
