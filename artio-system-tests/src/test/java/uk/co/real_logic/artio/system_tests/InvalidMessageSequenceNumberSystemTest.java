/*
 * Copyright 2015-2025 Real Logic Limited.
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
package uk.co.real_logic.artio.system_tests;

import io.aeron.archive.ArchivingMediaDriver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.opentest4j.AssertionFailedError;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

import java.io.IOException;

import static io.aeron.CommonContext.IPC_CHANNEL;
import static org.agrona.CloseHelper.close;
import static org.junit.jupiter.api.Assertions.fail;
import static uk.co.real_logic.artio.TestFixtures.*;
import static uk.co.real_logic.artio.system_tests.AbstractGatewayToGatewaySystemTest.TEST_TIMEOUT_IN_MS;
import static uk.co.real_logic.artio.system_tests.SystemTestUtil.*;

/**
 * A message that the session marks as invalid because it is past the resend range isn't counted as received, so if
 * the counterparty's resend doesn't include it, it is requested again. A handler that drops invalid messages, as
 * {@code OnMessageInfo.isValid()} suggests, then still receives it once.
 *
 * The test sends a TestRequest at the end and expects the ResendRequest before any Heartbeat.
 */
public class InvalidMessageSequenceNumberSystemTest
{
    private static final String TEST_REQ_ID = "afterTheGap";

    private final int port = unusedPort();

    private ArchivingMediaDriver mediaDriver;
    private FixEngine engine;

    private void setup()
    {
        mediaDriver = launchMediaDriver();

        delete(ACCEPTOR_LOGS);
        final EngineConfiguration config = new EngineConfiguration()
            .bindTo("localhost", port)
            .libraryAeronChannel(IPC_CHANNEL)
            .monitoringFile(acceptorMonitoringFile("engineCounters"))
            .logFileDir(ACCEPTOR_LOGS)
            .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysPersistent());
        configureAeronArchive(config.aeronArchiveContext());
        engine = FixEngine.launch(config);
    }

    @Test
    @Timeout(TEST_TIMEOUT_IN_MS)
    public void shouldRequestAMessagePastTheResendRangeIfTheResendDoesNotIncludeIt() throws IOException
    {
        setup();

        try (FixConnection connection = FixConnection.initiate(port))
        {
            connection.logon(false);
            connection.readLogon(1);

            // 2 is missing: a resend is requested, and the resend range ends at 3
            connection.sendExecutionReport(3, false);
            connection.readResendRequest(2, 0);

            // 4 is past the resend range: marked invalid and not counted as received
            connection.sendExecutionReport(4, false);

            // The counterparty handled the ResendRequest before sending 4, so its resend stops at 3
            connection.sendExecutionReport(2, true);
            connection.sendExecutionReport(3, true);

            // The resend is complete, but 4 was never received as valid, so it is requested
            connection.msgSeqNum(5).sendTestRequest(TEST_REQ_ID);
            assertNextMessageIsResendRequest(connection, 4, 0);
        }
    }

    private static void assertNextMessageIsResendRequest(
        final FixConnection connection, final int beginSeqNo, final int endSeqNo)
    {
        try
        {
            connection.readResendRequest(beginSeqNo, endSeqNo);
        }
        catch (final AssertionFailedError e)
        {
            fail("Expected ResendRequest " + beginSeqNo + ".." + endSeqNo + ", but the gateway sent: " +
                connection.lastMessageAsString().replace('\001', '|'), e);
        }
    }

    @AfterEach
    public void tearDown()
    {
        close(engine);
        cleanupMediaDriver(mediaDriver);
    }
}
