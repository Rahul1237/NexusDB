package io.nexusdb.storage.buffer;

import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fixed-capacity cache of pages from a {@link PageStore}.
 *
 * <p>Unpinned frames are kept in least-recently-used order. A frame with a
 * positive pin count is not a candidate. Evicting a dirty frame calls the
 * {@link DirtyPageFlusher} and, only if that returns, writes the page. The
 * pool does not close the store and does not interpret the log.
 *
 * <p>The returned {@link Page} is the frame image. It stays meaningful while
 * the pin count is positive. The pool lock does not cover mutations of those
 * bytes. Callers must not use the page after the matching unpin, and the
 * flusher must not call back into the pool. The pool lock is acquired before
 * the page-store lock and is held across the disk read and a dirty write.
 * {@link PageStore#write} forces the file, so a dirty eviction is a force.
 */
public final class BufferPool implements AutoCloseable {

    public static final int DEFAULT_CAPACITY = 256;

    private final PageStore store;
    private final DirtyPageFlusher flusher;
    private final int capacity;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Integer, Frame> frames = new HashMap<>();
    private Frame oldest;
    private Frame newest;
    private boolean closed;
    private boolean inCallback;

    public BufferPool(PageStore store, DirtyPageFlusher flusher) {
        this(store, DEFAULT_CAPACITY, flusher);
    }

    public BufferPool(PageStore store, int capacity, DirtyPageFlusher flusher) {
        this.store = Objects.requireNonNull(store, "store");
        this.flusher = Objects.requireNonNull(flusher, "flusher");
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        this.capacity = capacity;
    }

    public int capacity() {
        return capacity;
    }

    /**
     * Loads the page if needed and increments its pin count.
     * The returned image is the resident frame.
     */
    public Page pin(int pageId) {
        lock.lock();
        try {
            ensureUsable();
            Frame frame = frames.get(pageId);
            if (frame != null) {
                if (frame.pinCount == 0) {
                    unlink(frame);
                }
                frame.pinCount++;
                return frame.page;
            }
            Page loaded = store.read(pageId);
            if (frames.size() == capacity) {
                evictOldest();
            }
            Frame created = new Frame(loaded);
            created.pinCount = 1;
            frames.put(pageId, created);
            return created.page;
        } finally {
            lock.unlock();
        }
    }

    public void unpin(int pageId) {
        lock.lock();
        try {
            ensureUsable();
            Frame frame = frames.get(pageId);
            if (frame == null || frame.pinCount == 0) {
                throw new IllegalArgumentException("page " + pageId + " is not pinned");
            }
            frame.pinCount--;
            if (frame.pinCount == 0) {
                linkNewest(frame);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Marks a pinned tree page dirty. Page 0 and page 1 are written through
     * {@link PageStore}, not by eviction.
     */
    public void markDirty(int pageId) {
        lock.lock();
        try {
            ensureUsable();
            Frame frame = frames.get(pageId);
            if (frame == null || frame.pinCount == 0) {
                throw new IllegalArgumentException("page " + pageId + " is not pinned");
            }
            if (pageId <= 1) {
                throw new IllegalArgumentException("page " + pageId + " cannot be marked dirty in the pool");
            }
            frame.dirty = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes every dirty frame, including a frame that is still pinned, then
     * rejects later calls. The store stays open. A flush failure leaves this
     * pool open so the caller can retry.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            if (inCallback) {
                throw new IllegalStateException("buffer pool method called from the dirty-page flusher");
            }
            for (Frame frame : frames.values()) {
                if (frame.dirty) {
                    writeBack(frame);
                }
            }
            closed = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes dirty frames and leaves the pool open. A flusher failure stops the flush
     * and leaves the remaining dirty frames in place.
     */
    public void flush() {
        lock.lock();
        try {
            ensureUsable();
            for (Frame frame : List.copyOf(frames.values())) {
                if (frame.dirty) {
                    writeBack(frame);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops every resident frame without writing. Used when a simulated crash
     * throws away pages that were never flushed.
     */
    public void dropResident() {
        lock.lock();
        try {
            ensureUsable();
            for (Frame frame : frames.values()) {
                if (frame.pinCount != 0) {
                    throw new IllegalStateException("page " + frame.page.pageId() + " is pinned");
                }
            }
            frames.clear();
            oldest = null;
            newest = null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops a resident frame without writing it. The page must not be pinned.
     * A missing page is left unchanged. The tree uses this before {@code free}
     * so a stale frame cannot be flushed after the page is released.
     */
    public void discard(int pageId) {
        lock.lock();
        try {
            ensureUsable();
            Frame frame = frames.get(pageId);
            if (frame == null) {
                return;
            }
            if (frame.pinCount != 0) {
                throw new IllegalStateException("page " + pageId + " is pinned");
            }
            unlink(frame);
            frames.remove(pageId);
        } finally {
            lock.unlock();
        }
    }

    int residentCount() {
        lock.lock();
        try {
            return frames.size();
        } finally {
            lock.unlock();
        }
    }

    int pinCount(int pageId) {
        lock.lock();
        try {
            Frame frame = frames.get(pageId);
            return frame == null ? 0 : frame.pinCount;
        } finally {
            lock.unlock();
        }
    }

    boolean isDirty(int pageId) {
        lock.lock();
        try {
            Frame frame = frames.get(pageId);
            return frame != null && frame.dirty;
        } finally {
            lock.unlock();
        }
    }

    boolean isResident(int pageId) {
        lock.lock();
        try {
            return frames.containsKey(pageId);
        } finally {
            lock.unlock();
        }
    }

    /** Oldest unpinned page id first. */
    List<Integer> unpinnedFromOldest() {
        lock.lock();
        try {
            List<Integer> ids = new ArrayList<>();
            for (Frame frame = oldest; frame != null; frame = frame.newer) {
                ids.add(frame.page.pageId());
            }
            return ids;
        } finally {
            lock.unlock();
        }
    }

    private void evictOldest() {
        if (oldest == null) {
            throw new PoolExhaustedException("all " + capacity + " frames are pinned");
        }
        Frame victim = oldest;
        if (victim.pinCount != 0) {
            throw new IllegalStateException("pinned page " + victim.page.pageId() + " is on the eviction list");
        }
        if (victim.dirty) {
            writeBack(victim);
        }
        unlink(victim);
        frames.remove(victim.page.pageId());
    }

    private void writeBack(Frame frame) {
        inCallback = true;
        try {
            flusher.beforeWrite(frame.page);
            store.write(frame.page);
            frame.dirty = false;
        } finally {
            inCallback = false;
        }
    }

    private void unlink(Frame frame) {
        if (!frame.inLru) {
            throw new IllegalStateException("page " + frame.page.pageId() + " is not on the eviction list");
        }
        Frame older = frame.older;
        Frame newer = frame.newer;
        if (older != null) {
            older.newer = newer;
        } else {
            oldest = newer;
        }
        if (newer != null) {
            newer.older = older;
        } else {
            newest = older;
        }
        frame.older = null;
        frame.newer = null;
        frame.inLru = false;
    }

    private void linkNewest(Frame frame) {
        if (frame.inLru) {
            throw new IllegalStateException("page " + frame.page.pageId() + " is already on the eviction list");
        }
        frame.older = newest;
        frame.newer = null;
        if (newest != null) {
            newest.newer = frame;
        } else {
            oldest = frame;
        }
        newest = frame;
        frame.inLru = true;
    }

    private void ensureUsable() {
        if (inCallback) {
            throw new IllegalStateException("buffer pool method called from the dirty-page flusher");
        }
        if (closed) {
            throw new IllegalStateException("buffer pool is closed");
        }
    }

    private static final class Frame {
        private final Page page;
        private int pinCount;
        private boolean dirty;
        private boolean inLru;
        private Frame older;
        private Frame newer;

        private Frame(Page page) {
            this.page = page;
        }
    }
}
