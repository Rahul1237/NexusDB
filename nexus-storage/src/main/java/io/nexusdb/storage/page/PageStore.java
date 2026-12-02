package io.nexusdb.storage.page;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.common.NexusDbException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Page file {@code pages.db}. Public methods are serialized by one lock.
 * A {@link Page} passed to {@link #write(Page)} must not be mutated by another
 * thread during the call.
 *
 * <p>A mutation that returns has been forced, so a later {@link #open(Path)} in
 * a new process can read it. Several pages written by one {@link #allocate(PageType)}
 * are not crash-atomic. A crash before the commit record can leave a blank
 * allocated page. {@code LocalEngine} redoes committed tree updates. This
 * class does not replay the log.
 */
public final class PageStore implements AutoCloseable {

    private final Path file;
    private final FileChannel channel;
    private final ReentrantLock lock = new ReentrantLock();
    private boolean closed;

    private PageStore(Path file, FileChannel channel) {
        this.file = file;
        this.channel = channel;
    }

    public static PageStore create(Path directory) {
        Path dir = requireDirectory(directory, true);
        Path file = dir.resolve(PageLayout.FILE_NAME);
        if (Files.exists(file)) {
            throw new NexusDbException("page file already exists: " + file);
        }
        FileChannel channel = openChannel(file, true);
        PageStore store = new PageStore(file, channel);
        try {
            Page meta = Page.initialize(0, PageType.META);
            MetaFormat.initialize(meta, 2);
            Page bitmap = Page.initialize(1, PageType.BITMAP);
            AllocationBitmap.set(bitmap, 0);
            AllocationBitmap.set(bitmap, 1);
            store.writePage(meta);
            store.writePage(bitmap);
            store.forceUnlocked();
            return store;
        } catch (RuntimeException failure) {
            store.abandon();
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // The original failure is the one the caller should see.
            }
            throw failure;
        }
    }

    public static PageStore open(Path directory) {
        Path dir = requireDirectory(directory, false);
        Path file = dir.resolve(PageLayout.FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw new NexusDbException("page file does not exist: " + file);
        }
        FileChannel channel = openChannel(file, false);
        PageStore store = new PageStore(file, channel);
        try {
            store.verifyUnlocked();
            return store;
        } catch (RuntimeException failure) {
            store.abandon();
            throw failure;
        }
    }

    public Path file() {
        return file;
    }

    public int pageCount() {
        lock.lock();
        try {
            ensureOpen();
            return MetaFormat.pageCount(readPage(0));
        } finally {
            lock.unlock();
        }
    }

    public boolean isAllocated(int pageId) {
        lock.lock();
        try {
            ensureOpen();
            if (pageId < 0 || pageId >= MetaFormat.pageCount(readPage(0))) {
                return false;
            }
            return AllocationBitmap.isSet(readPage(1), pageId);
        } finally {
            lock.unlock();
        }
    }

    public Page read(int pageId) {
        lock.lock();
        try {
            ensureOpen();
            ensureAllocated(pageId);
            return readPage(pageId);
        } finally {
            lock.unlock();
        }
    }

    public void write(Page page) {
        Objects.requireNonNull(page, "page");
        lock.lock();
        try {
            ensureOpen();
            int pageId = page.pageId();
            if (pageId <= 1) {
                throw new IllegalArgumentException("meta and bitmap pages are owned by the store");
            }
            ensureAllocated(pageId);
            page.checkTreeHeader();
            writePage(page);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    public Page allocate(PageType type) {
        Objects.requireNonNull(type, "type");
        if (type != PageType.LEAF && type != PageType.INTERNAL) {
            throw new IllegalArgumentException("cannot allocate a " + type + " page");
        }
        lock.lock();
        try {
            ensureOpen();
            Page bitmap = readPage(1);
            int pageId = AllocationBitmap.findFirstClear(bitmap, 2);
            if (pageId < 0) {
                throw new NexusDbException("bitmap is full (" + AllocationBitmap.CAPACITY + " pages)");
            }
            int pageCount = MetaFormat.pageCount(readPage(0));
            if (pageId > pageCount) {
                throw new CorruptionException("next free page " + pageId + " is past page count " + pageCount);
            }
            Page created = Page.initialize(pageId, type);
            writePage(created);
            if (pageId == pageCount) {
                Page meta = readPage(0);
                MetaFormat.setPageCount(meta, pageCount + 1);
                writePage(meta);
            }
            AllocationBitmap.set(bitmap, pageId);
            writePage(bitmap);
            forceUnlocked();
            return created.copy();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Allocates an exact page id during redo. If the id is already allocated, the page is left as it is.
     */
    public void recoverAllocate(int pageId, PageType type) {
        Objects.requireNonNull(type, "type");
        if (type != PageType.LEAF && type != PageType.INTERNAL) {
            throw new IllegalArgumentException("cannot allocate a " + type + " page");
        }
        if (pageId <= 1) {
            throw new IllegalArgumentException("cannot allocate page " + pageId);
        }
        lock.lock();
        try {
            ensureOpen();
            int pageCount = MetaFormat.pageCount(readPage(0));
            if (pageId > pageCount) {
                throw new CorruptionException("redo page " + pageId + " is past page count " + pageCount);
            }
            Page bitmap = readPage(1);
            if (AllocationBitmap.isSet(bitmap, pageId)) {
                return;
            }
            Page created = Page.initialize(pageId, type);
            writePage(created);
            if (pageId == pageCount) {
                Page meta = readPage(0);
                MetaFormat.setPageCount(meta, pageCount + 1);
                writePage(meta);
            }
            AllocationBitmap.set(bitmap, pageId);
            writePage(bitmap);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    public void free(int pageId) {
        lock.lock();
        try {
            ensureOpen();
            if (pageId <= 1) {
                throw new IllegalArgumentException("cannot free page " + pageId);
            }
            Page meta = readPage(0);
            if (MetaFormat.root(meta) == pageId) {
                throw new IllegalArgumentException("cannot free the root page " + pageId);
            }
            ensureAllocated(pageId);
            Page bitmap = readPage(1);
            AllocationBitmap.clear(bitmap, pageId);
            writePage(bitmap);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    /**
     * @return root page id, or {@code 0} when no root has been set
     */
    public int rootPageId() {
        lock.lock();
        try {
            ensureOpen();
            return MetaFormat.root(readPage(0));
        } finally {
            lock.unlock();
        }
    }

    public void setRootPageId(int pageId) {
        lock.lock();
        try {
            ensureOpen();
            if (pageId != 0) {
                ensureAllocated(pageId);
                Page page = readPage(pageId);
                if (page.type() != PageType.LEAF && page.type() != PageType.INTERNAL) {
                    throw new IllegalArgumentException("root page " + pageId + " is not a tree page");
                }
            }
            Page meta = readPage(0);
            MetaFormat.setRoot(meta, pageId);
            writePage(meta);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    public long checkpointLsn() {
        lock.lock();
        try {
            ensureOpen();
            return MetaFormat.checkpointLsn(readPage(0));
        } finally {
            lock.unlock();
        }
    }

    public void setCheckpointLsn(long checkpointLsn) {
        lock.lock();
        try {
            ensureOpen();
            Page meta = readPage(0);
            MetaFormat.setCheckpointLsn(meta, checkpointLsn);
            writePage(meta);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    public void force() {
        lock.lock();
        try {
            ensureOpen();
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            forceUnlocked();
            try {
                channel.close();
            } catch (IOException failure) {
                throw new NexusDbException("Failed to close " + file, failure);
            }
            closed = true;
        } finally {
            lock.unlock();
        }
    }

    void markAllocatedBeyondEofForTest(int pageId) {
        lock.lock();
        try {
            ensureOpen();
            Page bitmap = readPage(1);
            AllocationBitmap.set(bitmap, pageId);
            writePage(bitmap);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    void markBitmapFullForTest() {
        lock.lock();
        try {
            ensureOpen();
            Page bitmap = readPage(1);
            AllocationBitmap.setAll(bitmap);
            writePage(bitmap);
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    private void verifyUnlocked() {
        long fileSize = fileSize();
        if (fileSize % PageLayout.PAGE_SIZE != 0 || fileSize < 2L * PageLayout.PAGE_SIZE) {
            throw new CorruptionException(
                    "page file length " + fileSize + " is not a whole number of pages at least 2: " + file);
        }
        if (fileSize / PageLayout.PAGE_SIZE > AllocationBitmap.CAPACITY) {
            throw new CorruptionException("page file exceeds bitmap capacity in " + file);
        }
        Page meta = readPage(0);
        MetaFormat.validate(meta, fileSize, file.toString());
        int pageCount = MetaFormat.pageCount(meta);
        Page bitmap = readPage(1);
        if (bitmap.type() != PageType.BITMAP) {
            throw new CorruptionException("page 1 is not a bitmap in " + file);
        }
        for (int pageId = 0; pageId < AllocationBitmap.CAPACITY; pageId++) {
            boolean allocated = AllocationBitmap.isSet(bitmap, pageId);
            if (pageId >= pageCount) {
                if (allocated) {
                    throw new CorruptionException("bitmap marks page " + pageId + " past end of file " + file);
                }
                continue;
            }
            if (pageId <= 1) {
                if (!allocated) {
                    throw new CorruptionException("page " + pageId + " is not marked allocated in " + file);
                }
                continue;
            }
            if (!allocated) {
                continue;
            }
            checkTreePage(readPage(pageId));
        }
        int root = MetaFormat.root(meta);
        if (root != 0) {
            if (root >= pageCount || !AllocationBitmap.isSet(bitmap, root)) {
                throw new CorruptionException("root page " + root + " is not allocated in " + file);
            }
            Page rootPage = readPage(root);
            if (rootPage.type() != PageType.LEAF && rootPage.type() != PageType.INTERNAL) {
                throw new CorruptionException("root page " + root + " is not a tree page in " + file);
            }
        }
    }

    private void checkTreePage(Page page) {
        if (page.type() != PageType.LEAF && page.type() != PageType.INTERNAL) {
            throw new CorruptionException("allocated page " + page.pageId() + " has type " + page.type() + " in " + file);
        }
        int start = page.freeStart();
        int end = page.freeEnd();
        if (start < PageLayout.BODY_OFFSET || end > PageLayout.BODY_LIMIT || start > end) {
            throw new CorruptionException("page " + page.pageId() + " has invalid free space in " + file);
        }
        if (page.rightSibling() < 0) {
            throw new CorruptionException("page " + page.pageId() + " has a negative sibling in " + file);
        }
    }

    private void ensureAllocated(int pageId) {
        if (pageId < 0 || pageId >= MetaFormat.pageCount(readPage(0))) {
            throw new IllegalArgumentException("page " + pageId + " is outside the file");
        }
        if (!AllocationBitmap.isSet(readPage(1), pageId)) {
            throw new IllegalArgumentException("page " + pageId + " is not allocated");
        }
    }

    private Page readPage(int pageId) {
        byte[] bytes = readAt((long) pageId * PageLayout.PAGE_SIZE);
        Page page = Page.wrapTrusted(bytes);
        if (!page.hasValidChecksum()) {
            throw new CorruptionException("checksum mismatch on page " + pageId + " in " + file);
        }
        if (page.pageId() != pageId) {
            throw new CorruptionException("page " + pageId + " header id is " + page.pageId() + " in " + file);
        }
        if (PageType.fromCode(bytes[PageLayout.TYPE] & 0xFF) == null) {
            throw new CorruptionException(
                    "unknown page type " + (bytes[PageLayout.TYPE] & 0xFF) + " on page " + pageId + " in " + file);
        }
        return page;
    }

    private void writePage(Page page) {
        page.stampChecksum();
        writeAt((long) page.pageId() * PageLayout.PAGE_SIZE, ByteBuffer.wrap(page.bytes()));
    }

    private byte[] readAt(long position) {
        byte[] bytes = new byte[PageLayout.PAGE_SIZE];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        try {
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, position + buffer.position());
                if (read < 0) {
                    throw new CorruptionException("unexpected end of file at position " + position + " in " + file);
                }
                if (read == 0) {
                    throw new NexusDbException("short read at position " + position + " in " + file);
                }
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to read " + file, failure);
        }
        return bytes;
    }

    private void writeAt(long position, ByteBuffer buffer) {
        try {
            while (buffer.hasRemaining()) {
                int wrote = channel.write(buffer, position + buffer.position());
                if (wrote == 0) {
                    throw new NexusDbException("short write at position " + position + " in " + file);
                }
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to write " + file, failure);
        }
    }

    private void forceUnlocked() {
        try {
            channel.force(true);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to force " + file, failure);
        }
    }

    private long fileSize() {
        try {
            return channel.size();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to size " + file, failure);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("page store is closed: " + file);
        }
    }

    private void abandon() {
        lock.lock();
        try {
            closed = true;
            try {
                channel.close();
            } catch (IOException ignored) {
                // Create or open is already failing. Keep that exception.
            }
        } finally {
            lock.unlock();
        }
    }

    private static FileChannel openChannel(Path file, boolean create) {
        try {
            if (create) {
                return FileChannel.open(
                        file,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
            }
            return FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open " + file, failure);
        }
    }

    private static Path requireDirectory(Path directory, boolean createIfMissing) {
        Objects.requireNonNull(directory, "directory");
        Path dir = directory.toAbsolutePath().normalize();
        try {
            if (Files.exists(dir) && !Files.isDirectory(dir)) {
                throw new NexusDbException("not a directory: " + dir);
            }
            if (!Files.isDirectory(dir)) {
                if (!createIfMissing) {
                    throw new NexusDbException("directory does not exist: " + dir);
                }
                Files.createDirectories(dir);
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open directory " + dir, failure);
        }
        return dir;
    }
}
