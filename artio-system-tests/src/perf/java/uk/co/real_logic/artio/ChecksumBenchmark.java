package uk.co.real_logic.artio;

import org.agrona.concurrent.UnsafeBuffer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
@Fork(3)
public class ChecksumBenchmark
{
    private UnsafeBuffer buffer = TestData.NEW_ORDER_SINGLE;

    @Benchmark
    public int checksumWithMask()
    {
        int total = 0;
        for (int index = 0; index < buffer.capacity(); index++)
        {
            total += buffer.getByte(index);
        }

        return total & 0xFF;
    }

    @Benchmark
    public int checksumWithModulo()
    {
        int total = 0;
        for (int index = 0; index < buffer.capacity(); index++)
        {
            total += buffer.getByte(index) & 0xFF;
        }

        return total % 256;
    }
}
