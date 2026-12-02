package io.nexusdb.raft;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.common.NexusDbException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32C;

/**
 * File-backed {@link RaftLog}: {@code raft.log} inside the given directory.
 *
 * <p>Layout (little-endian): a 16-byte header holding the magic {@code NXRFT},
 * a version and the absolute {@code firstIndex} (survives compaction), then
 * records {@code [u32 len][u64 index][u64 term][payload][u32 crc32c]}. The
 * last four bytes of each record are CRC32C over the preceding bytes of the
 * record. {@link #append(LogEntry)} forces the file before returning, so a
 * follower acknowledges an entry only once it is durable.
 *
 * <p>Group commit: {@link #appendBatched} writes records without forcing;
 * {@link #flush} makes them durable. A follower flushes before it answers an
 * AppendEntries (one force per RPC, not per entry). The leader may defer its
 * own force: its writes can be acknowledged by a majority before the
 * leader's copy is forced, which is safe — Raft requires the entry on a
 * majority, and any future leader must intersect that majority. Records
 * written but not forced are visible in the process (and survive a process
 * restart); only a power loss can tear them, and recovery then truncates the
 * unforced tail. {@link #close()} forces, so graceful shutdown is durable.
 *
 * <p>A torn trailing record (short read or bad CRC at the end) is truncated
 * on open. A corrupt record followed by a valid successor refuses to open,
 * mirroring the WAL rule.
 *
 * <p>The log is fully cached in memory on open (commands are small); the
 * file is the durable backing. Not thread-safe; {@link RaftNode} serializes
 * calls.
 */
public final class FileRaftLog implements RaftLog, AutoCloseable {

    public static final String LOG_FILE = "raft.log";

    private static final byte[] MAGIC = "NXRFT".getBytes(StandardCharsets.UTF_8);
    private static final byte VERSION = 1;
    private static final int HEADER_SIZE = 16;
    private static final int RECORD_OVERHEAD = 24; // len + index + term + crc

    private final FileChannel channel;
    private final List<LogEntry> entries = new ArrayList<>();
    private final List<Long> offsets = new ArrayList<>();
    private long firstIndex = 1;
    private long appendOffset;
    private long forceCount;
    private boolean closed;

    public FileRaftLog(Path directory) {
        Objects.requireNonNull(directory, "directory");
        try {
            Files.createDirectories(directory);
            this.channel = FileChannel.open(
                    directory.resolve(LOG_FILE),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            long size = channel.size();
            if (size == 0) {
                appendOffset = writeHeader(firstIndex);
                forceFile();
                return;
            }
            if (size < HEADER_SIZE) {
                throw new CorruptionException(
                        "raft.log header is torn: only " + size + " bytes, refusing to open");
            }
            recover(size);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open raft.log in " + directory, failure);
        }
    }

    @Override
    public long lastIndex() {
        if (entries.isEmpty()) {
            return firstIndex - 1;
        }
        return firstIndex + entries.size() - 1;
    }

    @Override
    public long termAt(long index) {
        return entryAt(index).term();
    }

    @Override
    public LogEntry entryAt(long index) {
        int offset = offsetOf(index);
        return entries.get(offset);
    }

    @Override
    public List<LogEntry> entriesFrom(long indexInclusive) {
        if (indexInclusive > lastIndex() + 1) {
            throw new IllegalArgumentException("index past the end of the log");
        }
        if (indexInclusive < firstIndex) {
            throw new IllegalArgumentException("index " + indexInclusive + " was compacted");
        }
        if (indexInclusive == lastIndex() + 1) {
            return List.of();
        }
        return List.copyOf(entries.subList(offsetOf(indexInclusive), entries.size()));
    }

    @Override
    public void append(LogEntry entry) {
        appendBatched(List.of(entry));
        flush();
    }

    @Override
    public void appendBatched(List<LogEntry> batch) {
        Objects.requireNonNull(batch, "batch");
        if (batch.isEmpty()) {
            return;
        }
        long next = lastIndex() + 1;
        try {
            for (LogEntry entry : batch) {
                byte[] record = encodeRecord(next, entry);
                ByteBuffer buffer = ByteBuffer.wrap(record);
                long written = 0;
                while (written < record.length) {
                    written += channel.write(buffer, appendOffset + written);
                }
                offsets.add(appendOffset);
                entries.add(entry);
                appendOffset += record.length;
                next++;
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to append to raft.log at index " + (lastIndex() + 1), failure);
        }
    }

    @Override
    public void flush() {
        forceFile();
    }

    /** Total {@code force} calls on this file since open (construction apart). Test observability. */
    long forceCount() {
        return forceCount;
    }

    private void forceFile() {
        try {
            channel.force(true);
            forceCount++;
        } catch (IOException failure) {
            throw new NexusDbException("Failed to force raft.log", failure);
        }
    }

    @Override
    public void truncateFrom(long indexInclusive) {
        if (indexInclusive < firstIndex) {
            clearContents();
            return;
        }
        if (indexInclusive <= lastIndex()) {
            int at = offsetOf(indexInclusive);
            long fileAt = offsets.get(at);
            entries.subList(at, entries.size()).clear();
            offsets.subList(at, offsets.size()).clear();
            truncateFile(fileAt);
        }
    }

    @Override
    public void compactThrough(long indexInclusive) {
        if (indexInclusive < firstIndex - 1) {
            return;
        }
        if (indexInclusive >= lastIndex()) {
            rewriteFile(List.of(), indexInclusive + 1);
            return;
        }
        int drop = offsetOf(indexInclusive) + 1;
        List<LogEntry> kept = List.copyOf(entries.subList(drop, entries.size()));
        rewriteFile(kept, indexInclusive + 1);
    }

    public long firstIndex() {
        return firstIndex;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            forceFile();
            channel.close();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to close raft.log", failure);
        }
    }

    private void recover(long size) throws IOException {
        byte[] all = new byte[(int) size];
        ByteBuffer buffer = ByteBuffer.wrap(all);
        long read = 0;
        while (read < size) {
            read += channel.read(buffer, read);
        }
        ByteBuffer view = ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!byteEquals(view, 0, MAGIC)) {
            throw new CorruptionException("raft.log does not start with the NXRFT magic");
        }
        firstIndex = view.getLong(5 + 1 + 2);
        long offset = HEADER_SIZE;
        long expectedIndex = firstIndex;
        while (offset + RECORD_OVERHEAD <= size) {
            int len = view.getInt((int) offset);
            if (len < RECORD_OVERHEAD || offset + len > size) {
                break;
            }
            if (!crcMatches(all, (int) offset, len)) {
                if (hasValidSuccessor(all, (int) (offset + len), size, expectedIndex + 1)) {
                    throw new CorruptionException(
                            "raft.log record at offset " + offset + " is corrupt but a valid successor exists");
                }
                break;
            }
            long index = view.getLong((int) offset + 4);
            long term = view.getLong((int) offset + 12);
            if (index != expectedIndex) {
                throw new CorruptionException(
                        "raft.log index " + index + " at offset " + offset + " is not the next entry " + expectedIndex);
            }
            int payloadLength = len - RECORD_OVERHEAD;
            byte[] payload = new byte[payloadLength];
            System.arraycopy(all, (int) offset + 4 + 16, payload, 0, payloadLength);
            entries.add(new LogEntry(term, payload));
            offsets.add(offset);
            expectedIndex++;
            offset += len;
        }
        appendOffset = offset;
        if (offset != size) {
            channel.truncate(offset);
            forceFile();
        }
    }

    private boolean hasValidSuccessor(byte[] all, int offset, long size, long expectedIndex) {
        if (offset + RECORD_OVERHEAD > size) {
            return false;
        }
        ByteBuffer view = ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int len = view.getInt(offset);
        if (len < RECORD_OVERHEAD || offset + len > size) {
            return false;
        }
        if (!crcMatches(all, offset, len)) {
            return false;
        }
        return view.getLong(offset + 4) == expectedIndex;
    }

    private boolean crcMatches(byte[] all, int offset, int len) {
        CRC32C crc = new CRC32C();
        crc.update(all, offset, len - 4);
        int expected = (int) crc.getValue();
        int actual = ByteBuffer.wrap(all, offset + len - 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
        return expected == actual;
    }

    private byte[] encodeRecord(long index, LogEntry entry) {
        byte[] payload = entry.command();
        int len = RECORD_OVERHEAD + payload.length;
        ByteBuffer buffer = ByteBuffer.allocate(len).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(len);
        buffer.putLong(index);
        buffer.putLong(entry.term());
        buffer.put(payload);
        CRC32C crc = new CRC32C();
        crc.update(buffer.array(), 0, len - 4);
        buffer.putInt(len - 4, (int) crc.getValue());
        return buffer.array();
    }

    private long writeHeader(long headerFirstIndex) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.put(MAGIC);
        buffer.put(VERSION);
        buffer.put((byte) 0);
        buffer.put((byte) 0);
        buffer.putLong(headerFirstIndex);
        buffer.position(0);
        long written = 0;
        while (written < HEADER_SIZE) {
            written += channel.write(buffer, written);
        }
        return HEADER_SIZE;
    }

    private void rewriteFile(List<LogEntry> kept, long newFirstIndex) {
        entries.clear();
        offsets.clear();
        firstIndex = newFirstIndex;
        try {
            long at = writeHeader(newFirstIndex);
            long index = newFirstIndex;
            for (LogEntry entry : kept) {
                byte[] record = encodeRecord(index, entry);
                ByteBuffer buffer = ByteBuffer.wrap(record);
                long written = 0;
                while (written < record.length) {
                    written += channel.write(buffer, at + written);
                }
                entries.add(entry);
                offsets.add(at);
                at += record.length;
                index++;
            }
            channel.truncate(at);
            appendOffset = at;
            forceFile();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to rewrite raft.log", failure);
        }
    }

    private void clearContents() {
        rewriteFile(List.of(), firstIndex);
    }

    private void truncateFile(long at) {
        try {
            channel.truncate(at);
            appendOffset = at;
            forceFile();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to truncate raft.log to " + at, failure);
        }
    }

    private static boolean byteEquals(ByteBuffer buffer, int offset, byte[] bytes) {
        for (int i = 0; i < bytes.length; i++) {
            if (buffer.get(offset + i) != bytes[i]) {
                return false;
            }
        }
        return true;
    }

    private int offsetOf(long index) {
        if (index < firstIndex || index > lastIndex()) {
            throw new IllegalArgumentException("no entry at index " + index);
        }
        return (int) (index - firstIndex);
    }
}
