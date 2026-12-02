package io.nexusdb.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import io.nexusdb.storage.engine.LocalEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ZipfianTest {

    @Test
    void drawsCoverTheIndexSpaceAndRepeatDeterministically() {
        Zipfian a = new Zipfian(1_000, 0.99, 7L);
        Zipfian b = new Zipfian(1_000, 0.99, 7L);
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 50_000; i++) {
            long idxA = a.nextIndex();
            long idxB = b.nextIndex();
            assertEquals(idxA, idxB, "same seed must reproduce");
            assertTrue(idxA >= 0 && idxA < 1_000, "out of range: " + idxA);
            seen.add(idxA);
        }
        // Zipfian over 1000 items with 50k draws should touch most items.
        assertTrue(seen.size() > 800, "unexpectedly low coverage: " + seen.size());
    }

    @Test
    void rejectsBadArguments() {
        assertThrows(IllegalArgumentException.class, () -> new Zipfian(0, 0.99, 1L));
        assertThrows(IllegalArgumentException.class, () -> new Zipfian(-5, 0.99, 1L));
    }

    @Test
    void keyFormation() {
        assertEquals("key-0000000042", Zipfian.key(42, 10));
    }
}

class WorkloadRunnerTest {

    @Test
    void runReportsFiniteThroughputAndLatencies(@TempDir Path temp) throws Exception {
        byte[] value = new byte[100];
        Arrays.fill(value, (byte) 'v');
        try (LocalEngine engine = LocalEngine.create(temp, LocalEngine.Sync.ALWAYS)) {
            for (long i = 0; i < 2_000; i++) {
                engine.put(Zipfian.key(i, 10).getBytes(StandardCharsets.UTF_8), value);
            }
            WorkloadRunner.Result result = WorkloadRunner.run(engine, "B", 2_000, 100, 2, 1, 42L, 1L);
            assertEquals("B", result.workload());
            assertTrue(result.operations() > 0, "expected ops, got " + result.operations());
            assertTrue(result.operationsPerSecond() > 0, "ops/sec must be positive");
            assertTrue(result.p50Nanos() > 0);
            assertTrue(result.p95Nanos() >= result.p50Nanos());
            assertTrue(result.p99Nanos() >= result.p95Nanos());
        }
    }

    @Test
    void rejectsUnknownWorkload(@TempDir Path temp) throws Exception {
        try (LocalEngine engine = LocalEngine.create(temp, LocalEngine.Sync.ALWAYS)) {
            assertThrows(IllegalArgumentException.class,
                    () -> WorkloadRunner.run(engine, "Z", 100, 100, 1, 1, 42L, 0L));
        }
    }
}
