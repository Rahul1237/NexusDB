package io.nexusdb.benchmark;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import io.nexusdb.storage.engine.LocalEngine;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * In-process local-engine micro-benchmarks: the working set (5,000 keys,
 * ~0.6 MB) fits inside the default 256-frame (1 MiB) buffer pool, so
 * steady-state operations are served from resident pages.
 *
 * Run with:
 *   java -cp &lt;nexus-benchmark jar + deps&gt; org.openjdk.jmh.Main io.nexusdb.benchmark.LocalGetBenchmarks
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 2, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(1)
public class LocalGetBenchmarks {

    private static final int KEYS = 5_000;

    private final byte[][] keys = new byte[KEYS][];
    private final Random rng = new Random(42);
    private LocalEngine engine;
    private final byte[] value = new byte[100];

    @Setup
    public void setup() throws Exception {
        Path dir = Files.createTempDirectory("nexusdb-jmh-hot");
        // Sync.ALWAYS: every put commits (forces the redo log) before it
        // returns. GROUPED is not usable here: with redo buffered in the
        // process, the no-steal buffer pool refuses to evict a dirty page
        // whose commit is not durable, so loading 5,000 keys into the
        // 1 MiB pool would overflow before a caller-side force().
        engine = LocalEngine.create(dir, LocalEngine.Sync.ALWAYS);
        for (int i = 0; i < KEYS; i++) {
            keys[i] = Zipfian.key(i, 10).getBytes(StandardCharsets.UTF_8);
            engine.put(keys[i], value);
        }
    }

    @TearDown
    public void teardown() {
        engine.close();
    }

    @Benchmark
    public void get(Blackhole bh) {
        bh.consume(engine.get(keys[rng.nextInt(KEYS)]));
    }

    @Benchmark
    public void put() {
        engine.put(keys[rng.nextInt(KEYS)], value);
    }
}
