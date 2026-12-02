package io.nexusdb.benchmark;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.nexusdb.storage.engine.LocalEngine;

/**
 * YCSB-style workload runner (see docs/benchmark-methodology.md).
 *
 * Workloads:
 *   A - 50% reads, 50% writes   (read-modify-write heavy)
 *   B - 95% reads, 5%  writes   (read mostly)
 *   C - 100% reads              (read only)
 *
 * Key distribution: zipfian over the dataset, seeded for reproducibility.
 * Latency: measured per operation; percentiles come from a fixed-size
 * reservoir sample per worker (stats ReservoirSampler) merged across
 * workers, so a long run doesn't balloon memory.
 * Durability: LocalEngine.Sync.ALWAYS (every put forces the WAL).
 *
 * Usage:
 *   java -cp ... io.nexusdb.benchmark.WorkloadRunner <workload=A|B|C> \
 *       <records> <valueBytes> <threads> <seconds> [seed] [warmupSeconds]
 */
public final class WorkloadRunner {

    /** Per-worker reservoir size; percentiles are computed from the merge. */
    private static final int RESERVOIR_SIZE = 200_000;

    public record Result(
            String workload,
            long records,
            int valueBytes,
            int threads,
            long operations,
            double operationsPerSecond,
            long p50Nanos, long p95Nanos, long p99Nanos,
            long seed) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("usage: WorkloadRunner <A|B|C> <records> <valueBytes> <threads> <seconds> [seed] [warmupSeconds]");
            System.exit(2);
        }
        String workload = args[0];
        long records = Long.parseLong(args[1]);
        int valueBytes = Integer.parseInt(args[2]);
        int threads = Integer.parseInt(args[3]);
        long seconds = Long.parseLong(args[4]);
        long seed = args.length > 5 ? Long.parseLong(args[5]) : 42L;
        long warmupSeconds = args.length > 6 ? Long.parseLong(args[6]) : 5L;
        Path dir = Files.createTempDirectory("nexusdb-benchmark");
        try (LocalEngine engine = LocalEngine.create(dir, LocalEngine.Sync.ALWAYS)) {
            byte[] value = new byte[valueBytes];
            Arrays.fill(value, (byte) 'v');
            for (long i = 0; i < records; i++) {
                engine.put(Zipfian.key(i, 10).getBytes(StandardCharsets.UTF_8), value);
            }
            Result result = run(engine, workload, records, valueBytes, threads, seconds, seed, warmupSeconds);
            System.out.printf("workload=%s records=%d valueBytes=%d threads=%d seed=%d%n",
                    result.workload(), result.records(), result.valueBytes(), result.threads(), result.seed());
            System.out.printf("operations=%d opsPerSec=%.1f p50=%dns p95=%dns p99=%dns%n",
                    result.operations(), result.operationsPerSecond(),
                    result.p50Nanos(), result.p95Nanos(), result.p99Nanos());
        }
    }

    public static Result run(LocalEngine engine, String workload, long records, int valueBytes,
                             int threads, long seconds, long seed, long warmupSeconds)
            throws InterruptedException, ExecutionException {
        double writeRatio = switch (workload) {
            case "A" -> 0.50;
            case "B" -> 0.05;
            case "C" -> 0.0;
            default -> throw new IllegalArgumentException("workload must be A, B, or C: " + workload);
        };
        byte[] value = new byte[valueBytes];
        Arrays.fill(value, (byte) 'v');

        // Warmup: unmeasured, same shape.
        runPhase(engine, records, value, threads, writeRatio, seed, warmupSeconds, false, null);

        List<ReservoirSampler> samplers = new ArrayList<>(threads);
        long started = System.nanoTime();
        runPhase(engine, records, value, threads, writeRatio, seed, seconds, true, samplers);
        long elapsedNanos = System.nanoTime() - started;
        long ops = 0;
        for (ReservoirSampler s : samplers) {
            ops += s.seen();
        }
        double opsPerSec = elapsedNanos > 0 ? (double) ops * 1_000_000_000.0 / elapsedNanos : 0.0;

        long[] all = merge(samplers);
        Arrays.sort(all);
        long p50 = percentile(all, 0.50);
        long p95 = percentile(all, 0.95);
        long p99 = percentile(all, 0.99);
        return new Result(workload, records, valueBytes, threads, ops, opsPerSec, p50, p95, p99, seed);
    }

    private static long[] merge(List<ReservoirSampler> samplers) {
        int total = 0;
        for (ReservoirSampler s : samplers) {
            total += s.size();
        }
        long[] all = new long[total];
        int pos = 0;
        for (ReservoirSampler s : samplers) {
            for (long v : s.samples()) {
                all[pos++] = v;
            }
        }
        return all;
    }

    private static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.min(sorted.length - 1, Math.max(0, idx));
        return sorted[idx];
    }

    private static void runPhase(LocalEngine engine, long records, byte[] value, int threads,
                                 double writeRatio, long seed, long seconds,
                                 boolean measure, List<ReservoirSampler> samplers)
            throws InterruptedException, ExecutionException {
        if (seconds <= 0) {
            return;
        }
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>(threads);
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        for (int t = 0; t < threads; t++) {
            final int slot = t;
            futures.add(pool.submit(() -> {
                Zipfian zipfian = new Zipfian(records, 0.99, seed + slot);
                Random rng = new Random(seed ^ (slot * 0x9E3779B97F4A7C15L));
                ReservoirSampler sampler = measure ? new ReservoirSampler(seed + slot) : null;
                try {
                    startGate.await();
                    while (System.nanoTime() < deadline) {
                        String key = Zipfian.key(zipfian.nextIndex(), 10);
                        byte[] k = key.getBytes(StandardCharsets.UTF_8);
                        long t0 = System.nanoTime();
                        if (rng.nextDouble() < writeRatio) {
                            engine.put(k, value);
                        } else {
                            engine.get(k);
                        }
                        if (sampler != null) {
                            sampler.add(System.nanoTime() - t0);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } finally {
                    if (sampler != null) {
                        synchronized (samplers) {
                            samplers.add(sampler);
                        }
                    }
                }
            }));
        }
        startGate.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
    }

    /**
     * Fixed-size reservoir sampler: keeps at most RESERVOIR_SIZE samples,
     * uniformly at random over the stream, so percentiles estimate the
     * full distribution without unbounded memory.
     */
    static final class ReservoirSampler {
        private final long[] samples = new long[RESERVOIR_SIZE];
        private final Random random;
        private long seen = 0;
        private int size = 0;

        ReservoirSampler(long seed) {
            this.random = new Random(seed);
        }

        void add(long latencyNanos) {
            seen++;
            if (size < samples.length) {
                samples[size++] = latencyNanos;
            } else if (seen <= Integer.MAX_VALUE) {
                int idx = random.nextInt((int) seen);
                if (idx < samples.length) {
                    samples[idx] = latencyNanos;
                }
            } else if (random.nextDouble() < (double) samples.length / (double) seen) {
                samples[random.nextInt(samples.length)] = latencyNanos;
            }
        }

        long seen() {
            return seen;
        }

        int size() {
            return size;
        }

        long[] samples() {
            return Arrays.copyOf(samples, size);
        }
    }
}
