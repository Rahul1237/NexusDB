package io.nexusdb.storage.wal;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.common.NexusDbException;
import io.nexusdb.storage.btree.InternalNode;
import io.nexusdb.storage.btree.LeafNode;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Redo log {@code wal.log}. Bytes stay in a process buffer until {@link #force()}.
 * A simulated crash drops that buffer. The durable prefix is the file.
 */
public final class Wal implements AutoCloseable {

    public static final String FILE_NAME = "wal.log";

    /**
     * Bytes occupied by the file header. A page log sequence number of 0 means the page has no redo,
     * so the first record starts after this header and its offset is never 0.
     */
    static final int HEADER_LENGTH = 8;

    private static final byte[] MAGIC = {'N', 'X', 'W', 'A', 'L', 1, 0, 0};

    private final Path file;
    private final FileChannel channel;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private long durableLength;
    private long durableCommitLsn;
    private long pendingCommitLsn = -1;
    private long lastCheckpointLsn;
    private boolean failNextForce;
    private boolean closed;

    private Wal(Path file, FileChannel channel, long durableLength) {
        this.file = file;
        this.channel = channel;
        this.durableLength = durableLength;
    }

    public static Wal create(Path directory) {
        Path file = directory.resolve(FILE_NAME);
        try {
            if (Files.exists(file)) {
                throw new NexusDbException("log already exists: " + file);
            }
            FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
            try {
                Wal wal = new Wal(file, channel, 0);
                wal.writeHeader();
                return wal;
            } catch (RuntimeException failure) {
                channel.close();
                throw failure;
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to create log " + file, failure);
        }
    }

    public static Wal open(Path directory) {
        Path file = directory.resolve(FILE_NAME);
        try {
            if (!Files.isRegularFile(file)) {
                throw new NexusDbException("log does not exist: " + file);
            }
            FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
            long size = channel.size();
            if (size > Integer.MAX_VALUE) {
                throw new NexusDbException("log is too large: " + file);
            }
            Wal wal = new Wal(file, channel, size);
            byte[] data = wal.readDurable();
            if (data.length < HEADER_LENGTH || !java.util.Arrays.equals(data, 0, HEADER_LENGTH, MAGIC, 0, HEADER_LENGTH)) {
                channel.close();
                throw new CorruptionException("log header is missing in " + file);
            }
            wal.rememberCommits(data);
            return wal;
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open log " + file, failure);
        }
    }

    public long durableCommitLsn() {
        lock.lock();
        try {
            return durableCommitLsn;
        } finally {
            lock.unlock();
        }
    }

    public void failNextForce() {
        lock.lock();
        try {
            failNextForce = true;
        } finally {
            lock.unlock();
        }
    }

    public void discardPending() {
        lock.lock();
        try {
            resetPending();
        } finally {
            lock.unlock();
        }
    }

    public long append(int type, int pageId, byte[] payload) {
        lock.lock();
        try {
            long lsn = durableLength + pending.size();
            byte[] record = WalRecord.encode(type, pageId, lsn, payload);
            pending.writeBytes(record);
            if (type == WalRecord.COMMIT) {
                pendingCommitLsn = lsn;
            }
            if (type == WalRecord.CHECKPOINT) {
                lastCheckpointLsn = lsn;
            }
            return lsn;
        } finally {
            lock.unlock();
        }
    }

    public void force() {
        lock.lock();
        try {
            forceUnlocked();
        } finally {
            lock.unlock();
        }
    }

    public void beforePageWrite(Page page) {
        lock.lock();
        try {
            long lsn = page.pageLsn();
            if (lsn <= 0 || lsn > durableCommitLsn) {
                throw new IllegalStateException("refusing to write page " + page.pageId() + " ahead of the committed log");
            }
            if (lsn >= durableLength) {
                forceUnlocked();
            }
        } finally {
            lock.unlock();
        }
    }

    public long appendCheckpoint() {
        return append(WalRecord.CHECKPOINT, 0, new byte[0]);
    }

    public long lastCheckpointLsn() {
        lock.lock();
        try {
            return lastCheckpointLsn;
        } finally {
            lock.unlock();
        }
    }

    private void forceUnlocked() {
        if (failNextForce) {
            failNextForce = false;
            resetPending();
            throw new SimulatedCrashException();
        }
        byte[] bytes = pending.toByteArray();
        if (bytes.length == 0) {
            return;
        }
        try {
            ByteBuffer slice = ByteBuffer.wrap(bytes);
            long position = durableLength;
            while (slice.hasRemaining()) {
                int wrote = channel.write(slice, position);
                if (wrote <= 0) {
                    throw new NexusDbException("log write failed: " + file);
                }
                position += wrote;
            }
            channel.force(true);
            durableLength = position;
            if (pendingCommitLsn >= 0) {
                durableCommitLsn = pendingCommitLsn;
            }
            resetPending();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to force log " + file, failure);
        }
    }

    private void resetPending() {
        pending.reset();
        pendingCommitLsn = -1;
    }

    /**
     * Truncates a torn tail and any uncommitted suffix, then redoes committed page records
     * whose log sequence number is newer than the page.
     */
    public void recover(PageStore store) {
        lock.lock();
        try {
            recoverUnlocked(store);
        } finally {
            lock.unlock();
        }
    }

    private void recoverUnlocked(PageStore store) {
        byte[] file = readDurable();
        int checkpoint = Math.toIntExact(store.checkpointLsn());
        if (checkpoint < 0 || checkpoint > file.length) {
            throw new CorruptionException("checkpoint is outside " + this.file);
        }
        if (checkpoint != 0 && checkpoint < HEADER_LENGTH) {
            throw new CorruptionException("checkpoint is inside the log header of " + this.file);
        }
        if (checkpoint != 0) {
            WalRecord marker = WalRecord.read(file, checkpoint);
            if (marker == null || !marker.intact() || marker.type != WalRecord.CHECKPOINT) {
                throw new CorruptionException("checkpoint is not a checkpoint record in " + this.file);
            }
        }
        int position = checkpoint == 0 ? HEADER_LENGTH : checkpoint;
        int keep = position;
        List<WalRecord> batch = new ArrayList<>();
        List<WalRecord> committed = new ArrayList<>();
        while (position < file.length) {
            WalRecord record = WalRecord.read(file, position);
            if (record == null || !record.intact()) {
                if (record != null && validRecordAfter(file, position + 1)) {
                    throw new CorruptionException("checksum mismatch before the end of " + this.file);
                }
                truncate(keep);
                break;
            }
            if (record.type == WalRecord.COMMIT) {
                committed.addAll(batch);
                batch.clear();
                keep = position + record.recordBytes;
            } else if (record.type == WalRecord.CHECKPOINT) {
                if (!batch.isEmpty()) {
                    throw new CorruptionException("checkpoint splits an uncommitted operation in " + this.file);
                }
                keep = position + record.recordBytes;
            } else {
                batch.add(record);
            }
            position += record.recordBytes;
        }
        if (position >= file.length && !batch.isEmpty()) {
            truncate(keep);
        }
        for (WalRecord record : committed) {
            apply(store, record);
        }
        durableCommitLsn = lastCommitIn(file, Math.min(keep, file.length));
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            try {
                channel.close();
            } catch (IOException failure) {
                throw new NexusDbException("Failed to close log " + file, failure);
            }
        } finally {
            lock.unlock();
        }
    }

    private void apply(PageStore store, WalRecord record) {
        switch (record.type) {
            case WalRecord.ALLOC -> {
                PageType type = PageType.fromCode(record.payload[0] & 0xFF);
                if (type == null) {
                    throw new CorruptionException("redo allocation has unknown type on page " + record.pageId);
                }
                store.recoverAllocate(record.pageId, type);
            }
            case WalRecord.FREE -> {
                if (store.isAllocated(record.pageId) && store.rootPageId() != record.pageId) {
                    store.free(record.pageId);
                }
            }
            case WalRecord.LEAF -> applyLeaf(store, record);
            case WalRecord.INTERNAL -> applyInternal(store, record);
            case WalRecord.NEW_ROOT -> store.setRootPageId(record.pageId);
            case WalRecord.COMMIT, WalRecord.CHECKPOINT -> {
                // The scan already used these to decide which records are committed.
            }
            default -> throw new CorruptionException("unknown redo type " + record.type + " in " + file);
        }
    }

    private static void applyLeaf(PageStore store, WalRecord record) {
        Page page = store.read(record.pageId);
        if (page.pageLsn() >= record.lsn) {
            return;
        }
        WalRecord.LeafImage image = WalRecord.leafImage(record.payload);
        page.setRightSibling(image.sibling());
        LeafNode.write(page, image.cells());
        page.setPageLsn(record.lsn);
        store.write(page);
    }

    private static void applyInternal(PageStore store, WalRecord record) {
        Page page = store.read(record.pageId);
        if (page.pageLsn() >= record.lsn) {
            return;
        }
        page.setRightSibling(0);
        InternalNode.write(page, WalRecord.internalImage(record.payload));
        page.setPageLsn(record.lsn);
        store.write(page);
    }

    private void rememberCommits(byte[] file) {
        durableCommitLsn = lastCommitIn(file, file.length);
    }

    private long lastCommitIn(byte[] file, int limit) {
        int position = HEADER_LENGTH;
        long commit = 0;
        while (position < limit) {
            WalRecord record = WalRecord.read(file, position);
            if (record == null || !record.intact()) {
                break;
            }
            if (record.type == WalRecord.COMMIT) {
                commit = record.lsn;
            }
            position += record.recordBytes;
        }
        return commit;
    }

    private boolean validRecordAfter(byte[] file, int start) {
        for (int offset = start; offset < file.length; offset++) {
            WalRecord record = WalRecord.read(file, offset);
            if (record != null && record.intact()) {
                return true;
            }
        }
        return false;
    }

    private byte[] readDurable() {
        byte[] data = new byte[(int) durableLength];
        ByteBuffer buffer = ByteBuffer.wrap(data);
        long position = 0;
        try {
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, position);
                if (read < 0) {
                    break;
                }
                position += read;
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to read log " + file, failure);
        }
        if (buffer.hasRemaining()) {
            return Arrays.copyOf(data, data.length - buffer.remaining());
        }
        return data;
    }

    private void writeHeader() {
        try {
            ByteBuffer buffer = ByteBuffer.wrap(MAGIC.clone());
            long position = 0;
            while (buffer.hasRemaining()) {
                int wrote = channel.write(buffer, position);
                if (wrote <= 0) {
                    throw new NexusDbException("log write failed: " + file);
                }
                position += wrote;
            }
            channel.force(true);
            durableLength = HEADER_LENGTH;
        } catch (IOException failure) {
            throw new NexusDbException("Failed to write log header " + file, failure);
        }
    }

    private void truncate(int length) {
        try {
            channel.truncate(length);
            durableLength = length;
        } catch (IOException failure) {
            throw new NexusDbException("Failed to truncate log " + file, failure);
        }
    }
}
