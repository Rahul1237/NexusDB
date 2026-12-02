package io.nexusdb.storage.engine;

import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.wal.EngineJournal;
import io.nexusdb.storage.wal.Wal;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One-process key-value engine. A put returns after its redo is durable when {@link Sync#ALWAYS}
 * is selected. Pages stay dirty until a checkpoint, a close, or eviction of an already committed page.
 *
 * <p>{@link Sync#GROUPED} keeps redo in a process buffer until {@link #force()}, {@link #checkpoint()},
 * or {@link #close()}. There is no timer thread. A grouped put that returns can be absent after a crash.
 * Gets and scans share a read lock. A mutation, a force, a checkpoint, and close hold the write lock.
 * A full buffer pool refuses to evict a page whose commit is not durable yet.
 */
public final class LocalEngine implements AutoCloseable {

    public enum Sync {
        ALWAYS,
        GROUPED
    }

    private final PageStore store;
    private final Wal wal;
    private final BufferPool pool;
    private final BplusTree tree;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private boolean closed;

    private LocalEngine(PageStore store, Wal wal, BufferPool pool, BplusTree tree) {
        this.store = store;
        this.wal = wal;
        this.pool = pool;
        this.tree = tree;
    }

    public static LocalEngine create(Path directory) {
        return create(directory, Sync.ALWAYS);
    }

    public static LocalEngine create(Path directory, Sync sync) {
        Objects.requireNonNull(sync, "sync");
        PageStore store = PageStore.create(directory);
        Wal wal = null;
        try {
            wal = Wal.create(directory);
            return openTree(store, wal, sync);
        } catch (RuntimeException failure) {
            if (wal != null) {
                wal.close();
            }
            store.close();
            throw failure;
        }
    }

    public static LocalEngine open(Path directory) {
        return open(directory, Sync.ALWAYS);
    }

    public static LocalEngine open(Path directory, Sync sync) {
        Objects.requireNonNull(sync, "sync");
        PageStore store = PageStore.open(directory);
        Wal wal = null;
        try {
            wal = Wal.open(directory);
            wal.recover(store);
            return openTree(store, wal, sync);
        } catch (RuntimeException failure) {
            if (wal != null) {
                wal.close();
            }
            store.close();
            throw failure;
        }
    }

    public void put(byte[] key, byte[] value) {
        lockWrite();
        try {
            ensureOpen();
            tree.put(key, value);
        } finally {
            unlockWrite();
        }
    }

    public Optional<byte[]> get(byte[] key) {
        lockRead();
        try {
            ensureOpen();
            return tree.get(key);
        } finally {
            unlockRead();
        }
    }

    public boolean delete(byte[] key) {
        lockWrite();
        try {
            ensureOpen();
            return tree.delete(key);
        } finally {
            unlockWrite();
        }
    }

    /**
     * @param expected current value, or {@code null} when the key must be absent
     * @param update new value, or {@code null} to delete the key
     */
    public boolean compareAndSet(byte[] key, byte[] expected, byte[] update) {
        lockWrite();
        try {
            ensureOpen();
            return tree.compareAndSet(key, expected, update);
        } finally {
            unlockWrite();
        }
    }

    public List<BplusTree.Entry> scan(byte[] startInclusive, byte[] endExclusive, int limit) {
        lockRead();
        try {
            ensureOpen();
            return tree.scan(startInclusive, endExclusive, limit);
        } finally {
            unlockRead();
        }
    }

    /**
     * Forces the log, flushes dirty pages, then records a checkpoint.
     * Recovery starts at that record.
     */
    public void checkpoint() {
        lockWrite();
        try {
            ensureOpen();
            wal.force();
            pool.flush();
            long lsn = wal.appendCheckpoint();
            wal.force();
            store.setCheckpointLsn(lsn);
        } finally {
            unlockWrite();
        }
    }

    public long checkpointLsn() {
        lockRead();
        try {
            ensureOpen();
            return store.checkpointLsn();
        } finally {
            unlockRead();
        }
    }

    public void force() {
        lockWrite();
        try {
            ensureOpen();
            wal.force();
        } finally {
            unlockWrite();
        }
    }

    public void crashOnNextForceForTest() {
        lockWrite();
        try {
            ensureOpen();
            wal.failNextForce();
        } finally {
            unlockWrite();
        }
    }

    /**
     * Drops the unforced log buffer and every cached page, then closes. This is the crash double:
     * bytes that were not forced are gone, and dirty pages are not written.
     */
    public void crashForTest() {
        lockWrite();
        try {
            if (closed) {
                return;
            }
            closed = true;
            wal.discardPending();
            pool.dropResident();
            pool.close();
            wal.close();
            store.close();
        } finally {
            unlockWrite();
        }
    }

    @Override
    public void close() {
        lockWrite();
        try {
            if (closed) {
                return;
            }
            wal.force();
            pool.close();
            wal.close();
            store.close();
            closed = true;
        } finally {
            unlockWrite();
        }
    }

    private static LocalEngine openTree(PageStore store, Wal wal, Sync sync) {
        BufferPool pool = new BufferPool(store, wal::beforePageWrite);
        try {
            BplusTree tree = BplusTree.open(store, pool, new EngineJournal(wal, sync == Sync.ALWAYS));
            return new LocalEngine(store, wal, pool, tree);
        } catch (RuntimeException failure) {
            pool.close();
            throw failure;
        }
    }

    void runWithReadLock(Runnable action) {
        lockRead();
        try {
            action.run();
        } finally {
            unlockRead();
        }
    }

    boolean tryLockWrite() {
        return lock.writeLock().tryLock();
    }

    void unlockWriteForTest() {
        unlockWrite();
    }

    private void lockRead() {
        lock.readLock().lock();
    }

    private void unlockRead() {
        lock.readLock().unlock();
    }

    private void lockWrite() {
        lock.writeLock().lock();
    }

    private void unlockWrite() {
        lock.writeLock().unlock();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("engine is closed");
        }
    }
}
