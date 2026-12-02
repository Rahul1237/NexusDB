package io.nexusdb.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.common.NexusDbException;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BufferPoolTest {

    @TempDir
    Path directory;

    @Test
    void defaultCapacityIsOneMebibyteOfPages() {
        assertEquals(256, BufferPool.DEFAULT_CAPACITY);
        try (PageStore store = PageStore.create(directory);
                BufferPool pool = new BufferPool(store, page -> { })) {
            assertEquals(256, pool.capacity());
        }
    }

    @Test
    void pinnedPageIsNeverEvicted() {
        try (PageStore store = PageStore.create(directory)) {
            int pinned = leaf(store);
            int cold = leaf(store);
            int incoming = leaf(store);
            try (BufferPool pool = new BufferPool(store, 2, page -> { })) {
                pool.pin(pinned);
                pool.pin(cold);
                pool.unpin(cold);
                pool.pin(incoming);

                assertEquals(1, pool.pinCount(pinned));
                assertTrue(pool.isResident(pinned));
                assertFalse(pool.isResident(cold));
                assertTrue(pool.isResident(incoming));
                assertEquals(List.of(), pool.unpinnedFromOldest());
            }
        }
    }

    @Test
    void fullOfPinsRejectsTheNextLoad() {
        try (PageStore store = PageStore.create(directory)) {
            int first = leaf(store);
            int second = leaf(store);
            try (BufferPool pool = new BufferPool(store, 1, page -> { })) {
                pool.pin(first);
                PoolExhaustedException failure = assertThrows(PoolExhaustedException.class, () -> pool.pin(second));
                assertTrue(failure.getMessage().contains("pinned"));
                assertTrue(pool.isResident(first));
                assertEquals(1, pool.pinCount(first));
                assertEquals(1, pool.residentCount());
            }
        }
    }

    @Test
    void hitMovesAnUnpinnedPageToNewest() {
        try (PageStore store = PageStore.create(directory)) {
            int oldest = leaf(store);
            int middle = leaf(store);
            int newest = leaf(store);
            int incoming = leaf(store);
            try (BufferPool pool = new BufferPool(store, 3, page -> { })) {
                touch(pool, oldest);
                touch(pool, middle);
                touch(pool, newest);
                assertEquals(List.of(oldest, middle, newest), pool.unpinnedFromOldest());

                pool.pin(oldest);
                pool.unpin(oldest);
                assertEquals(List.of(middle, newest, oldest), pool.unpinnedFromOldest());

                pool.pin(incoming);
                assertFalse(pool.isResident(middle));
                assertTrue(pool.isResident(newest));
                assertTrue(pool.isResident(oldest));
                assertTrue(pool.isResident(incoming));
            }
        }
    }

    @Test
    void extraPinsStayOffTheEvictionListUntilTheLastUnpin() {
        try (PageStore store = PageStore.create(directory)) {
            int pageId = leaf(store);
            try (BufferPool pool = new BufferPool(store, 1, page -> { })) {
                pool.pin(pageId);
                pool.pin(pageId);
                pool.unpin(pageId);
                assertEquals(1, pool.pinCount(pageId));
                assertEquals(List.of(), pool.unpinnedFromOldest());
                pool.unpin(pageId);
                assertEquals(0, pool.pinCount(pageId));
                assertEquals(List.of(pageId), pool.unpinnedFromOldest());
                assertThrows(IllegalArgumentException.class, () -> pool.unpin(pageId));
                assertEquals(0, pool.pinCount(pageId));
            }
        }
    }

    @Test
    void failedFlushKeepsTheDirtyFrameAndSkipsTheWrite() {
        try (PageStore store = PageStore.create(directory)) {
            int original = leaf(store);
            int incoming = leaf(store);
            AtomicLong seenLsn = new AtomicLong();
            AtomicBoolean failedOnce = new AtomicBoolean();
            DirtyPageFlusher flusher = page -> {
                seenLsn.set(page.pageLsn());
                if (failedOnce.compareAndSet(false, true)) {
                    throw new NexusDbException("log force failed");
                }
            };
            try (BufferPool pool = new BufferPool(store, 1, flusher)) {
                Page page = pool.pin(original);
                page.setPageLsn(1L);
                page.putBody(0, new byte[] {1, 2, 3, 4});
                pool.markDirty(original);
                page.setPageLsn(99L);
                pool.unpin(original);

                assertThrows(NexusDbException.class, () -> pool.pin(incoming));
                assertEquals(99L, seenLsn.get());
                assertTrue(pool.isResident(original));
                assertTrue(pool.isDirty(original));
                assertFalse(pool.isResident(incoming));
                assertArrayEquals(new byte[] {0, 0, 0, 0}, store.read(original).getBody(0, 4));
                assertEquals(0L, store.read(original).pageLsn());
            }
        }
    }

    @Test
    void successfulEvictionFlushesTheCurrentLsnThenWrites() {
        try (PageStore store = PageStore.create(directory)) {
            int original = leaf(store);
            int incoming = leaf(store);
            AtomicLong seenLsn = new AtomicLong();
            try (BufferPool pool = new BufferPool(store, 1, page -> seenLsn.set(page.pageLsn()))) {
                Page page = pool.pin(original);
                page.putBody(0, new byte[] {9, 8, 7, 6});
                pool.markDirty(original);
                page.setPageLsn(0x1122334455667788L);
                pool.unpin(original);
                pool.pin(incoming);

                assertEquals(0x1122334455667788L, seenLsn.get());
                assertFalse(pool.isResident(original));
                Page stored = store.read(original);
                assertArrayEquals(new byte[] {9, 8, 7, 6}, stored.getBody(0, 4));
                assertEquals(0x1122334455667788L, stored.pageLsn());
            }
        }
    }

    @Test
    void closeWritesAPageThatIsStillPinned() {
        try (PageStore store = PageStore.create(directory)) {
            int pageId = leaf(store);
            BufferPool pool = new BufferPool(store, 1, page -> { });
            Page page = pool.pin(pageId);
            page.putBody(0, new byte[] {8, 8, 8, 8});
            pool.markDirty(pageId);
            pool.close();

            assertArrayEquals(new byte[] {8, 8, 8, 8}, store.read(pageId).getBody(0, 4));
            assertEquals(3, store.pageCount());
        }
    }

    @Test
    void closeWritesDirtyPagesAndLeavesTheStoreOpen() {
        try (PageStore store = PageStore.create(directory)) {
            int pageId = leaf(store);
            BufferPool pool = new BufferPool(store, 1, page -> { });
            Page page = pool.pin(pageId);
            page.putBody(0, new byte[] {4, 5, 6, 7});
            pool.markDirty(pageId);
            pool.unpin(pageId);
            pool.close();
            pool.close();

            assertArrayEquals(new byte[] {4, 5, 6, 7}, store.read(pageId).getBody(0, 4));
            assertThrows(IllegalStateException.class, () -> pool.pin(pageId));
            assertEquals(3, store.pageCount());
        }
    }

    @Test
    void flusherMustNotReenterThePool() {
        try (PageStore store = PageStore.create(directory)) {
            int original = leaf(store);
            int incoming = leaf(store);
            BufferPool[] holder = new BufferPool[1];
            AtomicBoolean reentered = new AtomicBoolean();
            holder[0] = new BufferPool(store, 1, page -> {
                if (reentered.compareAndSet(false, true)) {
                    holder[0].pin(incoming);
                }
            });
            try (BufferPool pool = holder[0]) {
                Page page = pool.pin(original);
                page.putBody(0, new byte[] {1});
                pool.markDirty(original);
                pool.unpin(original);
                assertThrows(IllegalStateException.class, () -> pool.pin(incoming));
                assertTrue(pool.isResident(original));
                assertTrue(pool.isDirty(original));
                assertArrayEquals(new byte[] {0, 0, 0, 0}, store.read(original).getBody(0, 4));
            }
        }
    }

    @Test
    void twoThreadsPinningAMissingPageShareOneFrame() throws Exception {
        try (PageStore store = PageStore.create(directory);
                BufferPool pool = new BufferPool(store, 2, page -> { })) {
            int pageId = leaf(store);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                Future<Page> first = executor.submit(() -> pinTogether(pool, pageId, ready, start));
                Future<Page> second = executor.submit(() -> pinTogether(pool, pageId, ready, start));
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                Page left = first.get(5, TimeUnit.SECONDS);
                Page right = second.get(5, TimeUnit.SECONDS);
                assertSame(left, right);
                assertEquals(1, pool.residentCount());
                assertEquals(2, pool.pinCount(pageId));
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void discardDropsADirtyFrameWithoutWriting() {
        try (PageStore store = PageStore.create(directory)) {
            int original = leaf(store);
            int incoming = leaf(store);
            try (BufferPool pool = new BufferPool(store, 1, page -> {
                throw new AssertionError("flushed page " + page.pageId());
            })) {
                Page page = pool.pin(original);
                page.putBody(0, new byte[] {1, 2, 3, 4});
                pool.markDirty(original);
                pool.unpin(original);
                pool.discard(original);
                pool.discard(incoming);
                assertFalse(pool.isResident(original));
                pool.pin(incoming);
                assertArrayEquals(new byte[] {0, 0, 0, 0}, store.read(original).getBody(0, 4));
            }
        }
    }

    @Test
    void rejectsBadUse() {
        Path nested = directory.resolve("invalid-capacity");
        assertThrows(IllegalArgumentException.class, () -> {
            try (PageStore store = PageStore.create(nested)) {
                new BufferPool(store, 0, page -> { });
            }
        });
        try (PageStore store = PageStore.create(directory)) {
            int pageId = leaf(store);
            try (BufferPool pool = new BufferPool(store, 1, page -> {
                throw new AssertionError("clean page " + page.pageId() + " was flushed");
            })) {
                assertThrows(IllegalArgumentException.class, () -> pool.markDirty(pageId));
                pool.pin(0);
                assertThrows(IllegalArgumentException.class, () -> pool.markDirty(0));
                pool.unpin(0);
                pool.pin(pageId);
                assertFalse(pool.isResident(0));
                pool.unpin(pageId);
                pool.pin(pageId);
                Page page = pool.pin(pageId);
                assertEquals(pageId, page.pageId());
            }
        }
    }

    private static int leaf(PageStore store) {
        return store.allocate(PageType.LEAF).pageId();
    }

    private static void touch(BufferPool pool, int pageId) {
        pool.pin(pageId);
        pool.unpin(pageId);
    }

    private static Page pinTogether(BufferPool pool, int pageId, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        assertTrue(start.await(5, TimeUnit.SECONDS));
        return pool.pin(pageId);
    }
}
