package io.nexusdb.raft;

import io.nexusdb.common.Checksums;
import io.nexusdb.common.CorruptionException;
import io.nexusdb.common.NexusDbException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.zip.CRC32C;

/**
 * File-backed {@link PersistentState}: one small file per concern.
 *
 * <ul>
 *   <li>{@code raft.state} — 8-byte header, one 16-byte record
 *       ({@code term}, {@code votedFor}, CRC). Rewritten and forced on every
 *       persist (survives a crash even after it is tiny).</li>
 *   <li>{@code raft.snapshot} — one record: the snapshot's index, term and
 *       bytes, then a CRC. Rewritten on every persist.</li>
 * </ul>
 *
 * A file whose bytes do not agree with their CRC refuses to open (the same
 * rule as the WAL). Missing files mean "never persisted yet".
 *
 * <p>Not thread-safe; {@link RaftNode} serializes calls.
 */
public final class FilePersistentState implements PersistentState, AutoCloseable {

    public static final String STATE_FILE = "raft.state";
    public static final String SNAPSHOT_FILE = "raft.snapshot";

    private static final byte VERSION = 1;
    private static final byte[] MAGIC = "NXRST".getBytes(StandardCharsets.UTF_8);
    private static final int STATE_RECORD_BYTES = 24; // 8 header + 8 term + 4 votedFor + 4 crc

    private final Path statePath;
    private final Path snapshotPath;
    private final FileChannel stateChannel;

    public FilePersistentState(Path directory) {
        Objects.requireNonNull(directory, "directory");
        try {
            Files.createDirectories(directory);
            this.statePath = directory.resolve(STATE_FILE);
            this.snapshotPath = directory.resolve(SNAPSHOT_FILE);
            this.stateChannel = FileChannel.open(
                    statePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (stateChannel.size() == 0) {
                writeState(0, null);
            }
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open persistent state in " + directory, failure);
        }
    }

    @Override
    public State loadState() {
        byte[] bytes = readAll(statePath);
        if (bytes == null) {
            return new State(0, null);
        }
        if (bytes.length != stateRecordSize()) {
            throw new CorruptionException("raft.state has an invalid size: " + bytes.length);
        }
        verifyCrc(bytes, 0, bytes.length, statePath);
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.position(8);
        long term = buffer.getLong();
        int votedFor = buffer.getInt();
        return new State(term, votedFor < 0 ? null : votedFor);
    }

    @Override
    public void persistState(long term, Integer votedFor) {
        writeState(term, votedFor);
    }

    @Override
    public StoredSnapshot loadSnapshot() {
        byte[] bytes = readAll(snapshotPath);
        if (bytes == null) {
            return null;
        }
        if (bytes.length < 16) {
            throw new CorruptionException("raft.snapshot is too short: " + bytes.length + " bytes");
        }
        verifyCrc(bytes, 0, bytes.length, snapshotPath);
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        long index = buffer.getLong(8);
        long term = buffer.getLong(16);
        if (index < 0) {
            throw new CorruptionException("raft.snapshot has a negative index");
        }
        byte[] data = new byte[bytes.length - 28];
        buffer.position(24);
        buffer.get(data);
        return new StoredSnapshot(index, term, data);
    }

    @Override
    public void persistSnapshot(long lastIncludedIndex, long lastIncludedTerm, byte[] data) {
        Objects.requireNonNull(data, "data");
        try (FileChannel channel = FileChannel.open(
                snapshotPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.allocate(24 + data.length + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buffer.put(MAGIC);
            buffer.put((byte) 0);
            buffer.put((byte) 0);
            buffer.put((byte) 0);
            buffer.putLong(lastIncludedIndex);
            buffer.putLong(lastIncludedTerm);
            buffer.put(data);
            CRC32C crc = new CRC32C();
            crc.update(buffer.array(), 0, 24 + data.length);
            buffer.putInt(24 + data.length, (int) crc.getValue());
            buffer.position(0);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to persist raft snapshot", failure);
        }
    }

    @Override
    public void close() {
        try {
            stateChannel.close();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to close raft.state", failure);
        }
    }

    private void writeState(long term, Integer votedFor) {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(stateRecordSize()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buffer.put(MAGIC);
            buffer.put(VERSION);
            buffer.put((byte) 0);
            buffer.put((byte) 0);
            buffer.putLong(term);
            buffer.putInt(votedFor == null ? -1 : votedFor);
            CRC32C crc = new CRC32C();
            crc.update(buffer.array(), 0, stateRecordSize() - 4);
            buffer.putInt(stateRecordSize() - 4, (int) crc.getValue());
            buffer.position(0);
            long written = 0;
            while (buffer.hasRemaining()) {
                written += stateChannel.write(buffer, written);
            }
            stateChannel.force(true);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to persist raft.state", failure);
        }
    }

    private static int stateRecordSize() {
        return STATE_RECORD_BYTES;
    }

    private static byte[] readAll(Path path) {
        try {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            return Files.readAllBytes(path);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to read " + path, failure);
        }
    }

    private static void verifyCrc(byte[] bytes, int offset, int length, Path path) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, offset, length - 4);
        int expected = (int) crc.getValue();
        int actual = ByteBuffer.wrap(bytes, offset + length - 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
        if (expected != actual) {
            throw new CorruptionException(path + " failed its checksum at the trailing CRC");
        }
    }
}
