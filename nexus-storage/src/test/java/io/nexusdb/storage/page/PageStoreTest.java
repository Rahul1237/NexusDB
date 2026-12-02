package io.nexusdb.storage.page;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.common.Checksums;
import io.nexusdb.common.CorruptionException;
import io.nexusdb.common.NexusDbException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PageStoreTest {

    @TempDir
    Path directory;

    @Test
    void createWritesLittleEndianMetaAndReopens() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            assertEquals(2, store.pageCount());
            assertTrue(store.isAllocated(0));
            assertTrue(store.isAllocated(1));
            assertFalse(store.isAllocated(2));
            assertEquals(0, store.rootPageId());
            assertEquals(0L, store.checkpointLsn());
            assertEquals(PageType.META, store.read(0).type());
            assertEquals(PageType.BITMAP, store.read(1).type());
        }

        byte[] file = Files.readAllBytes(directory.resolve(PageLayout.FILE_NAME));
        assertEquals('N', file[PageLayout.META_MAGIC]);
        assertEquals('X', file[PageLayout.META_MAGIC + 1]);
        assertEquals('D', file[PageLayout.META_MAGIC + 2]);
        assertEquals('B', file[PageLayout.META_MAGIC + 3]);
        assertEquals(1, file[PageLayout.META_VERSION] & 0xFF);
        assertEquals(0, file[PageLayout.META_VERSION + 1] & 0xFF);
        assertEquals(0x00, file[PageLayout.META_PAGE_SIZE] & 0xFF);
        assertEquals(0x10, file[PageLayout.META_PAGE_SIZE + 1] & 0xFF);
        assertEquals(2, file[PageLayout.META_PAGE_COUNT] & 0xFF);
        int storedChecksum = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).getInt(PageLayout.CHECKSUM_OFFSET);
        assertEquals(Checksums.crc32c(file, 0, PageLayout.CHECKSUM_OFFSET), storedChecksum);

        try (PageStore reopened = PageStore.open(directory)) {
            assertEquals(2, reopened.pageCount());
        }
    }

    @Test
    void writtenPageSurvivesReopen() throws IOException {
        byte[] payload = new byte[PageLayout.bodySize()];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 17);
        }
        int pageId;
        try (PageStore store = PageStore.create(directory)) {
            Page leaf = store.allocate(PageType.LEAF);
            pageId = leaf.pageId();
            leaf.setPageLsn(0x0102030405060708L);
            leaf.setCellCount(3);
            leaf.setRightSibling(0);
            leaf.setFlags(7);
            leaf.putBody(0, payload);
            store.write(leaf);
            Page internal = store.allocate(PageType.INTERNAL);
            assertEquals(pageId + 1, internal.pageId());
            store.setRootPageId(pageId);
            store.setCheckpointLsn(Long.MIN_VALUE);
        }

        try (PageStore store = PageStore.open(directory)) {
            Page leaf = store.read(pageId);
            assertEquals(PageType.LEAF, leaf.type());
            assertEquals(0x0102030405060708L, leaf.pageLsn());
            assertEquals(3, leaf.cellCount());
            assertEquals(0, leaf.rightSibling());
            assertEquals(7, leaf.flags());
            assertArrayEquals(payload, leaf.getBody(0, payload.length));
            assertTrue(leaf.hasValidChecksum());
            assertEquals(pageId, store.rootPageId());
            assertEquals(Long.MIN_VALUE, store.checkpointLsn());
            assertEquals(PageType.INTERNAL, store.read(pageId + 1).type());
        }
    }

    @Test
    void freeReusesTheLowestIdAndClearsThePage() {
        try (PageStore store = PageStore.create(directory)) {
            int first = store.allocate(PageType.LEAF).pageId();
            int second = store.allocate(PageType.LEAF).pageId();
            int third = store.allocate(PageType.LEAF).pageId();
            Page stale = store.read(second);
            stale.putBody(0, new byte[] {1, 2, 3, 4});
            store.write(stale);
            store.free(second);

            assertFalse(store.isAllocated(second));
            assertThrows(IllegalArgumentException.class, () -> store.read(second));
            Page reused = store.allocate(PageType.LEAF);
            assertEquals(second, reused.pageId());
            assertArrayEquals(new byte[] {0, 0, 0, 0}, reused.getBody(0, 4));
            assertEquals(first, store.read(first).pageId());
            assertEquals(third, store.read(third).pageId());
            assertTrue(store.pageCount() >= third + 1);
        }
    }

    @Test
    void rejectsStructuralMistakes() {
        try (PageStore store = PageStore.create(directory)) {
            Page leaf = store.allocate(PageType.LEAF);
            store.setRootPageId(leaf.pageId());
            assertThrows(IllegalArgumentException.class, () -> store.free(0));
            assertThrows(IllegalArgumentException.class, () -> store.free(1));
            assertThrows(IllegalArgumentException.class, () -> store.free(leaf.pageId()));
            assertThrows(IllegalArgumentException.class, () -> store.free(leaf.pageId() + 5));
            assertThrows(IllegalArgumentException.class, () -> store.write(Page.initialize(0, PageType.META)));
            assertThrows(IllegalArgumentException.class, () -> store.allocate(PageType.META));
            assertThrows(IllegalArgumentException.class, () -> store.setRootPageId(1));
            assertThrows(IllegalArgumentException.class, () -> store.read(99));
            store.setRootPageId(0);
            store.free(leaf.pageId());
            assertThrows(IllegalArgumentException.class, () -> store.free(leaf.pageId()));
        }
    }

    @Test
    void tornChecksumIsRejectedOnOpen() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            Page leaf = store.allocate(PageType.LEAF);
            leaf.putBody(0, new byte[] {9, 8, 7});
            store.write(leaf);
        }
        poke(directory.resolve(PageLayout.FILE_NAME), 2, PageLayout.BODY_OFFSET, (byte) 0xFF);
        CorruptionException failure = assertThrows(CorruptionException.class, () -> PageStore.open(directory));
        assertTrue(failure.getMessage().contains("checksum"));
        assertTrue(failure.getMessage().contains("page 2"));
    }

    @Test
    void checksummedUnknownVersionIsRejected() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            assertEquals(2, store.pageCount());
        }
        rewritePage(directory.resolve(PageLayout.FILE_NAME), 0, page -> page.bytes()[PageLayout.META_VERSION] = 2);
        CorruptionException failure = assertThrows(CorruptionException.class, () -> PageStore.open(directory));
        assertTrue(failure.getMessage().contains("version"));
    }

    @Test
    void checksummedUnknownTypeIsRejected() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            store.allocate(PageType.LEAF);
        }
        rewritePage(directory.resolve(PageLayout.FILE_NAME), 2, page -> page.bytes()[PageLayout.TYPE] = 99);
        CorruptionException failure = assertThrows(CorruptionException.class, () -> PageStore.open(directory));
        assertTrue(failure.getMessage().contains("type"));
    }

    @Test
    void negativeSiblingIsRejected() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            store.allocate(PageType.LEAF);
        }
        rewritePage(
                directory.resolve(PageLayout.FILE_NAME),
                2,
                page -> ByteBuffer.wrap(page.bytes()).order(ByteOrder.LITTLE_ENDIAN).putInt(PageLayout.RIGHT_SIBLING, -1));
        CorruptionException failure = assertThrows(CorruptionException.class, () -> PageStore.open(directory));
        assertTrue(failure.getMessage().contains("sibling"));
    }

    @Test
    void truncatedFileIsRejected() throws IOException {
        try (PageStore store = PageStore.create(directory)) {
            store.allocate(PageType.LEAF);
        }
        Path file = directory.resolve(PageLayout.FILE_NAME);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }
        assertThrows(CorruptionException.class, () -> PageStore.open(directory));
    }

    @Test
    void bitmapBitPastEndOfFileIsRejected() {
        try (PageStore store = PageStore.create(directory)) {
            store.markAllocatedBeyondEofForTest(100);
        }
        CorruptionException failure = assertThrows(CorruptionException.class, () -> PageStore.open(directory));
        assertTrue(failure.getMessage().contains("past end"));
    }

    @Test
    void fullBitmapRejectsAnotherAllocate() {
        try (PageStore store = PageStore.create(directory)) {
            store.markBitmapFullForTest();
            NexusDbException failure = assertThrows(NexusDbException.class, () -> store.allocate(PageType.LEAF));
            assertTrue(failure.getMessage().contains("bitmap"));
        }
    }

    @Test
    void freedPageWithABadChecksumDoesNotBlockOpen() throws IOException {
        int kept;
        int freed;
        try (PageStore store = PageStore.create(directory)) {
            kept = store.allocate(PageType.LEAF).pageId();
            freed = store.allocate(PageType.LEAF).pageId();
            store.free(freed);
        }
        poke(directory.resolve(PageLayout.FILE_NAME), freed, PageLayout.BODY_OFFSET, (byte) 1);
        try (PageStore reopened = PageStore.open(directory)) {
            assertTrue(reopened.isAllocated(kept));
            assertFalse(reopened.isAllocated(freed));
            assertEquals(freed, reopened.allocate(PageType.LEAF).pageId());
        }
    }

    @Test
    void concurrentAllocatesReturnDistinctPages() throws Exception {
        try (PageStore store = PageStore.create(directory)) {
            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                Set<Future<Integer>> futures = new HashSet<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> store.allocate(PageType.LEAF).pageId()));
                }
                Set<Integer> ids = new HashSet<>();
                for (Future<Integer> future : futures) {
                    ids.add(future.get());
                }
                assertEquals(threads, ids.size());
                assertEquals(2 + threads, store.pageCount());
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void createAndOpenRejectMissingOrExistingFiles(@TempDir Path other) throws IOException {
        assertThrows(NexusDbException.class, () -> PageStore.open(other));
        try (PageStore store = PageStore.create(directory)) {
            assertEquals(PageLayout.FILE_NAME, store.file().getFileName().toString());
        }
        assertThrows(NexusDbException.class, () -> PageStore.create(directory));
        Path file = other.resolve("not-a-directory");
        Files.write(file, new byte[] {1});
        assertThrows(NexusDbException.class, () -> PageStore.create(file));
    }

    @Test
    void closeIsIdempotentAndFurtherCallsFail() {
        PageStore store = PageStore.create(directory);
        store.close();
        store.close();
        assertThrows(IllegalStateException.class, store::pageCount);
    }

    private static void poke(Path file, int pageId, int offset, byte value) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            one.put(value);
            one.flip();
            int wrote = channel.write(one, (long) pageId * PageLayout.PAGE_SIZE + offset);
            assertEquals(1, wrote);
            channel.force(true);
        }
    }

    private static void rewritePage(Path file, int pageId, java.util.function.Consumer<Page> edit) throws IOException {
        byte[] all = Files.readAllBytes(file);
        int offset = pageId * PageLayout.PAGE_SIZE;
        Page page = Page.wrapTrusted(Arrays.copyOfRange(all, offset, offset + PageLayout.PAGE_SIZE));
        edit.accept(page);
        page.stampChecksum();
        System.arraycopy(page.bytes(), 0, all, offset, PageLayout.PAGE_SIZE);
        Files.write(file, all);
    }
}
