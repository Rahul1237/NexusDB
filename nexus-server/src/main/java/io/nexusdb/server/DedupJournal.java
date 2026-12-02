package io.nexusdb.server;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32C;

/**
 * Durable cursor + dedup window for {@link KvStateMachine}: append-only file
 * {@code kv-dedup.log} with one record per applied index, in arrival order.
 * On open the records rebuild the last {@code window} results (arrival order
 * is the window's own order) and the apply cursor. A no-op marker record
 * advances the cursor without a dedup entry.
 *
 * <p>Records: {@code [u32 len][u8 kind][u64 index][u32 keyLen][dedupKey]
 * [u8 resultLen][result][u32 crc]}. A torn trailing record is truncated on
 * open; corruption with a valid successor refuses to open, mirroring the
 * other NexusDB logs.
 *
 * <p>Append + force ordering: the journal write is forced after the engine
 * executed the command (the engine's own WAL is already durable by then
 * under {@code sync=always}), so a crash between engine execution and
 * journal force loses only the record of that command: a restart re-executes
 * it once. {@code PUT} and {@code DELETE} are idempotent; a retried
 * {@code CAS} could observe not-applied. Closing that window needs a
 * transactional coupling of the two logs, which is out of scope.
 */
final class DedupJournal implements AutoCloseable {

    static final String FILE = "kv-dedup.log";

    private static final byte[] MAGIC = "NXDED".getBytes(StandardCharsets.UTF_8);
    private static final byte VERSION = 1;
    private static final int HEADER_SIZE = 8;
    private static final int RECORD_OVERHEAD = 22;
    private static final byte KIND_NOOP = 0;
    private static final byte KIND_ENTRY = 1;

    private final FileChannel channel;
    private final int window;
    private final Replay replay;
    private long appendOffset;
    private long records;

    /** Rebuilt machine state from a previous incarnation. */
    record Replay(long lastApplied, Map<String, byte[]> results) {
    }

    /** Full single-pass scan result. */
    private record Scan(long lastApplied, Map<String, byte[]> results, long offset, long records) {
    }

    private DedupJournal(FileChannel channel, int window, Replay replay) {
        this.channel = channel;
        this.window = window;
        this.replay = replay;
    }

    /** Opens (or creates) the journal and replays prior appends. */
    static DedupJournal open(Path path, int window) {
        Objects.requireNonNull(path, "path");
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            FileChannel channel = FileChannel.open(
                    path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            long size = channel.size();
            if (size == 0) {
                ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                header.put(MAGIC);
                header.put(VERSION);
                header.put((byte) 0);
                header.put((byte) 0);
                byte[] bytes = header.array();
                ByteBuffer toWrite = ByteBuffer.wrap(bytes);
                while (toWrite.hasRemaining()) {
                    toWrite.position(toWrite.position() + channel.write(toWrite));
                }
                channel.force(true);
                DedupJournal journal = new DedupJournal(channel, window, new Replay(0, new LinkedHashMap<>()));
                journal.appendOffset = HEADER_SIZE;
                return journal;
            }
            if (size < HEADER_SIZE) {
                throw new CorruptionException("kv-dedup.log header is torn: " + size + " bytes");
            }
            byte[] all = new byte[(int) size];
            ByteBuffer buffer = ByteBuffer.wrap(all);
            long read = 0;
            while (read < size) {
                read += channel.read(buffer, read);
            }
            Scan scan = replayAll(all, window);
            DedupJournal journal =
                    new DedupJournal(channel, window, new Replay(scan.lastApplied(), scan.results()));
            journal.appendOffset = scan.offset();
            journal.records = scan.records();
            if (journal.appendOffset != size) {
                channel.truncate(journal.appendOffset);
                channel.force(true);
            }
            return journal;
        } catch (IOException failure) {
            throw new NexusDbException("Failed to open " + path, failure);
        }
    }

    Replay replay() {
        return replay;
    }

    /** Appends one record for an applied (or no-op) index and forces it. */
    void append(long index, String dedupKey, byte[] result) {
        byte[] record = encode(index, dedupKey, result);
        try {
            writeRecord(record);
            channel.force(true);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to append to kv-dedup.log at index " + index, failure);
        }
    }

    /** True once the journal holds more than twice the window: the machine then rewrites it. */
    boolean shouldCompact() {
        return records > 2L * window;
    }

    /**
     * Rewrites the journal from the machine's current state, dropping
     * records the window already forgot. Called by the machine after
     * {@link #shouldCompact()}, and by snapshot restore.
     */
    void rewriteFrom(long lastApplied, Map<String, byte[]> results) {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(HEADER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buffer.put(MAGIC);
            buffer.put(VERSION);
            buffer.put((byte) 0);
            buffer.put((byte) 0);
            byte[] header = buffer.array();
            channel.truncate(0);
            ByteBuffer toWrite = ByteBuffer.wrap(header);
            while (toWrite.hasRemaining()) {
                toWrite.position(toWrite.position() + channel.write(toWrite));
            }
            appendOffset = HEADER_SIZE;
            records = 0;
            List<Map.Entry<String, byte[]>> ordered = new ArrayList<>(results.entrySet());
            long syntheticIndex = 0;
            for (Map.Entry<String, byte[]> entry : ordered) {
                syntheticIndex++;
                writeRecord(encode(syntheticIndex, entry.getKey(), entry.getValue()));
            }
            if (ordered.size() < lastApplied) {
                writeRecord(encode(lastApplied, null, null));
            }
            channel.force(true);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to rewrite kv-dedup.log", failure);
        }
    }

    @Override
    public void close() {
        try {
            channel.close();
        } catch (IOException failure) {
            throw new NexusDbException("Failed to close kv-dedup.log", failure);
        }
    }

    private static Scan replayAll(byte[] all, int window) {
        ByteBuffer view = ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!byteEquals(view, MAGIC)) {
            throw new CorruptionException("kv-dedup.log does not start with the NXDED magic");
        }
        Map<String, byte[]> results = new LinkedHashMap<>();
        long lastApplied = 0;
        long previous = 0;
        long records = 0;
        long offset = HEADER_SIZE;
        while (offset + RECORD_OVERHEAD <= all.length) {
            int len = view.getInt((int) offset);
            if (len < RECORD_OVERHEAD || offset + len > all.length) {
                break;
            }
            if (!crcMatches(all, (int) offset, len)) {
                if (hasValidSuccessor(all, (int) (offset + len))) {
                    throw new CorruptionException(
                            "kv-dedup.log record at offset " + offset + " is corrupt but a valid successor exists");
                }
                break;
            }
            byte kind = view.get((int) offset + 4);
            long index = view.getLong((int) offset + 5);
            if (index <= previous) {
                throw new CorruptionException(
                        "kv-dedup.log index out of order at offset " + offset + ": " + index + " after " + previous);
            }
            previous = index;
            lastApplied = index;
            if (kind == KIND_ENTRY) {
                int keyLen = view.getInt((int) offset + 13);
                byte[] keyBytes = new byte[keyLen];
                view.get((int) offset + 17, keyBytes);
                byte resultLen = view.get((int) (offset + 17 + keyLen));
                byte[] result = new byte[resultLen];
                view.get((int) (offset + 17 + keyLen + 1), result);
                String key = new String(keyBytes, StandardCharsets.UTF_8);
                results.put(key, result);
                while (results.size() > window) {
                    String eldest = results.keySet().iterator().next();
                    results.remove(eldest);
                }
            }
            records++;
            offset += len;
        }
        return new Scan(lastApplied, results, offset, records);
    }

    private void writeRecord(byte[] record) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(record);
        long written = 0;
        while (written < record.length) {
            written += channel.write(buffer, appendOffset + written);
        }
        appendOffset += record.length;
        records++;
    }

    private static byte[] encode(long index, String dedupKey, byte[] result) {
        byte kind = dedupKey == null ? KIND_NOOP : KIND_ENTRY;
        byte[] keyBytes = dedupKey == null ? new byte[0] : dedupKey.getBytes(StandardCharsets.UTF_8);
        byte[] resultBytes = result == null ? new byte[0] : result;
        int len = RECORD_OVERHEAD + keyBytes.length + resultBytes.length;
        ByteBuffer buffer = ByteBuffer.allocate(len).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(len);
        buffer.put(kind);
        buffer.putLong(index);
        buffer.putInt(keyBytes.length);
        buffer.put(keyBytes);
        buffer.put((byte) resultBytes.length);
        buffer.put(resultBytes);
        CRC32C crc = new CRC32C();
        crc.update(buffer.array(), 0, len - 4);
        buffer.putInt(len - 4, (int) crc.getValue());
        return buffer.array();
    }

    private static boolean hasValidSuccessor(byte[] all, int offset) {
        if (offset + RECORD_OVERHEAD > all.length) {
            return false;
        }
        int len = ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(offset);
        if (len < RECORD_OVERHEAD || offset + len > all.length) {
            return false;
        }
        return crcMatches(all, offset, len);
    }

    private static boolean crcMatches(byte[] all, int offset, int len) {
        CRC32C crc = new CRC32C();
        crc.update(all, offset, len - 4);
        int expected = (int) crc.getValue();
        int actual = ByteBuffer.wrap(all, offset + len - 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
        return expected == actual;
    }

    private static boolean byteEquals(ByteBuffer buffer, byte[] bytes) {
        for (int i = 0; i < bytes.length; i++) {
            if (buffer.get(i) != bytes[i]) {
                return false;
            }
        }
        return true;
    }
}
