package io.nexusdb.benchmark;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.PageStore;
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
 * Cold-cache micro-benchmarks: 200,000 keys (~24 MB of leaf payload) with
 * the default 256-frame (1 MiB) buffer pool, so most lookups miss the pool
 * and read from the page file. The tree is opened with no redo log (the
 * class under test here is the pool + B+ tree read/write path, not the
 * WAL); dirty pages still flush to the file on eviction.
 *
 * Run with:
 *   java -cp &lt;nexus-benchmark jar + deps&gt; org.openjdk.jmh.Main io.nexusdb.benchmark.ColdCacheBenchmarks
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 2, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(1)
public class ColdCacheBenchmarks {

    private static final int KEYS = 200_000;

    private final byte[][] keys = new byte[KEYS][];
    private final Random rng = new Random(42);
    private final byte[] value = new byte[100];

    private PageStore store;
    private BufferPool pool;
    private BplusTree tree;

    @Setup
    public void setup() throws Exception {
        Path dir = Files.createTempDirectory("nexusdb-jmh-cold");
        store = PageStore.create(dir);
        pool = new BufferPool(store, page -> {
        });
        tree = BplusTree.open(store, pool);
        for (int i = 0; i < KEYS; i++) {
            keys[i] = Zipfian.key(i, 10).getBytes(StandardCharsets.UTF_8);
            tree.put(keys[i], value);
        }
        pool.flush();
    }

    @TearDown
    public void teardown() {
        pool.close();
        store.close();
    }

    @Benchmark
    public void get(Blackhole bh) {
        bh.consume(tree.get(keys[rng.nextInt(KEYS)]));
    }

    @Benchmark
    public void put() {
        tree.put(keys[rng.nextInt(KEYS)], value);
    }
}
