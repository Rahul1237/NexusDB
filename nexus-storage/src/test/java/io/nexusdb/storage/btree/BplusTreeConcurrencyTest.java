package io.nexusdb.storage.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.PageStore;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BplusTreeConcurrencyTest {

    @TempDir
    Path directory;

    @Test
    void readersShareTheLockWhileAWriterWaits() throws Exception {
        try (Harness harness = Harness.open(directory)) {
            harness.tree.put(new byte[] {1}, new byte[] {1});
            CountDownLatch holding = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Thread holder = new Thread(() -> harness.tree.runWithReadLock(() -> {
                holding.countDown();
                await(release);
            }));
            holder.start();
            assertTrue(holding.await(5, TimeUnit.SECONDS));

            CountDownLatch secondReader = new CountDownLatch(1);
            Thread reader = new Thread(() -> harness.tree.runWithReadLock(secondReader::countDown));
            reader.start();
            assertTrue(secondReader.await(5, TimeUnit.SECONDS));
            reader.join(5_000);

            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                var got = executor.submit(() -> harness.tree.get(new byte[] {1}));
                var scanned = executor.submit(() -> harness.tree.scan(null, null, 10).size());
                assertArrayEquals(new byte[] {1}, got.get(5, TimeUnit.SECONDS).orElseThrow());
                assertEquals(1, scanned.get(5, TimeUnit.SECONDS));
                assertFalse(harness.tree.tryLockWrite());
            } finally {
                release.countDown();
                holder.join(5_000);
                executor.shutdownNow();
            }
            assertTrue(harness.tree.tryLockWrite());
            harness.tree.unlockWriteForTest();
        }
    }

    @Test
    void rejectedKeyDoesNotKeepTheWriteLock() throws Exception {
        try (Harness harness = Harness.open(directory)) {
            assertThrows(IllegalArgumentException.class, () -> harness.tree.put(new byte[BplusTree.MAX_KEY_LENGTH + 1], new byte[] {1}));
            assertFalse(harness.tree.writeLocked());
            java.util.concurrent.atomic.AtomicBoolean acquired = new java.util.concurrent.atomic.AtomicBoolean();
            Thread other = new Thread(() -> {
                if (harness.tree.tryLockWrite()) {
                    acquired.set(true);
                    harness.tree.unlockWriteForTest();
                }
            });
            other.start();
            other.join(5_000);
            assertFalse(other.isAlive());
            assertTrue(acquired.get());
        }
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

    private static final class Harness implements AutoCloseable {
        private final PageStore store;
        private final BufferPool pool;
        private final BplusTree tree;

        private Harness(PageStore store, BufferPool pool, BplusTree tree) {
            this.store = store;
            this.pool = pool;
            this.tree = tree;
        }

        private static Harness open(Path directory) {
            PageStore store = PageStore.create(directory);
            BufferPool pool = new BufferPool(store, 16, page -> { });
            return new Harness(store, pool, BplusTree.open(store, pool));
        }

        @Override
        public void close() {
            pool.close();
            store.close();
        }
    }
}
