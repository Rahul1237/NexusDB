package io.nexusdb.storage.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.btree.UnsignedBytes;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalEngineConcurrencyTest {

    private static final int KEYS = 8;
    private static final int VALUE_LENGTH = 200;

    @TempDir
    Path directory;

    @Test
    void readersShareTheEngineLockWhileAWriterWaits() throws Exception {
        try (LocalEngine engine = LocalEngine.create(directory, LocalEngine.Sync.GROUPED)) {
            engine.put(new byte[] {1}, new byte[] {1});
            CountDownLatch holding = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Thread holder = new Thread(() -> engine.runWithReadLock(() -> {
                holding.countDown();
                await(release);
            }));
            holder.start();
            assertTrue(holding.await(5, TimeUnit.SECONDS));
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<byte[]> got = executor.submit(() -> engine.get(new byte[] {1}).orElseThrow());
                Future<Integer> scanned = executor.submit(() -> engine.scan(null, null, 10).size());
                assertArrayEquals(new byte[] {1}, got.get(5, TimeUnit.SECONDS));
                assertEquals(1, scanned.get(5, TimeUnit.SECONDS));
                assertFalse(engine.tryLockWrite());
            } finally {
                release.countDown();
                holder.join(5_000);
                executor.shutdownNow();
            }
            assertTrue(engine.tryLockWrite());
            engine.unlockWriteForTest();
        }
    }

    @Test
    void rejectedKeyDoesNotKeepTheEngineLock() throws Exception {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            assertThrows(IllegalArgumentException.class, () -> engine.put(new byte[BplusTree.MAX_KEY_LENGTH + 1], new byte[] {1}));
            java.util.concurrent.atomic.AtomicBoolean acquired = new java.util.concurrent.atomic.AtomicBoolean();
            Thread other = new Thread(() -> {
                if (engine.tryLockWrite()) {
                    acquired.set(true);
                    engine.unlockWriteForTest();
                }
            });
            other.start();
            other.join(5_000);
            assertFalse(other.isAlive());
            assertTrue(acquired.get());
        }
    }

    @Test
    void readersSeeWholeValuesWhileWritersReplaceDistinctKeys() throws Exception {
        LocalEngine engine = LocalEngine.create(directory, LocalEngine.Sync.GROUPED);
        byte[][] latest = new byte[KEYS][];
        try {
            for (int id = 0; id < KEYS; id++) {
                latest[id] = value(0);
                engine.put(key(id), latest[id]);
            }
            int writers = 4;
            int readers = 4;
            ExecutorService executor = Executors.newFixedThreadPool(writers + readers);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> tasks = new ArrayList<>();
            try {
                for (int owner = 0; owner < writers; owner++) {
                    int writer = owner;
                    tasks.add(executor.submit(() -> {
                        await(start);
                        try {
                            for (int generation = 1; generation <= 5; generation++) {
                                for (int id = writer; id < KEYS; id += writers) {
                                    byte[] next = value(generation);
                                    engine.put(key(id), next);
                                    latest[id] = next;
                                }
                            }
                        } catch (RuntimeException error) {
                            failure.compareAndSet(null, error);
                        }
                    }));
                }
                for (int reader = 0; reader < readers; reader++) {
                    tasks.add(executor.submit(() -> {
                        await(start);
                        try {
                            for (int sample = 0; sample < 20; sample++) {
                                List<BplusTree.Entry> entries = engine.scan(null, null, 100);
                                assertEquals(KEYS, entries.size());
                                byte[] previous = null;
                                for (BplusTree.Entry entry : entries) {
                                    assertTrue(uniform(entry.value()));
                                    if (previous != null) {
                                        assertTrue(UnsignedBytes.compare(previous, entry.key()) < 0);
                                    }
                                    previous = entry.key();
                                }
                                assertTrue(uniform(engine.get(key(sample % KEYS)).orElseThrow()));
                            }
                        } catch (RuntimeException error) {
                            failure.compareAndSet(null, error);
                        }
                    }));
                }
                start.countDown();
                for (Future<?> task : tasks) {
                    task.get(30, TimeUnit.SECONDS);
                }
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
            assertNull(failure.get());
            for (int id = 0; id < KEYS; id++) {
                assertArrayEquals(latest[id], engine.get(key(id)).orElseThrow());
            }
        } finally {
            engine.close();
        }
    }

    private static byte[] key(int id) {
        return new byte[] {(byte) id};
    }

    private static byte[] value(int generation) {
        byte[] bytes = new byte[VALUE_LENGTH];
        Arrays.fill(bytes, (byte) generation);
        return bytes;
    }

    private static boolean uniform(byte[] value) {
        if (value.length != VALUE_LENGTH) {
            return false;
        }
        for (byte piece : value) {
            if (piece != value[0]) {
                return false;
            }
        }
        return true;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for the lock test");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
