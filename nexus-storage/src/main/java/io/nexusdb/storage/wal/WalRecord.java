package io.nexusdb.storage.wal;

import io.nexusdb.common.Checksums;
import io.nexusdb.common.CorruptionException;
import io.nexusdb.storage.btree.InternalNode;
import io.nexusdb.storage.btree.LeafNode;
import io.nexusdb.storage.page.Page;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * One little-endian log record. The log sequence number is the file offset of the record.
 * The CRC32C covers every byte before the checksum.
 */
final class WalRecord {

    static final int ALLOC = 1;
    static final int FREE = 2;
    static final int LEAF = 3;
    static final int INTERNAL = 4;
    static final int NEW_ROOT = 5;
    static final int COMMIT = 6;
    static final int CHECKPOINT = 7;

    static final int HEADER = 20;
    static final int MIN_BYTES = 24;

    final int type;
    final int pageId;
    final long lsn;
    final byte[] payload;
    final int recordBytes;

    private WalRecord(int type, int pageId, long lsn, byte[] payload, int recordBytes) {
        this.type = type;
        this.pageId = pageId;
        this.lsn = lsn;
        this.payload = payload;
        this.recordBytes = recordBytes;
    }

    static byte[] encode(int type, int pageId, long lsn, byte[] payload) {
        int recordBytes = HEADER + payload.length + 4;
        ByteBuffer buffer = ByteBuffer.allocate(recordBytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(recordBytes);
        buffer.putShort((short) type);
        buffer.putShort((short) 0);
        buffer.putInt(pageId);
        buffer.putLong(lsn);
        buffer.put(payload);
        int crc = Checksums.crc32c(buffer.array(), 0, recordBytes - 4);
        buffer.putInt(crc);
        return buffer.array();
    }

    static byte[] leafPayload(Page page) {
        List<LeafNode.Cell> cells = LeafNode.read(page);
        int size = 4 + 2;
        for (LeafNode.Cell cell : cells) {
            size += 4 + cell.key.length + cell.value.length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(page.rightSibling());
        buffer.putShort((short) cells.size());
        for (LeafNode.Cell cell : cells) {
            buffer.putShort((short) cell.key.length);
            buffer.putShort((short) cell.value.length);
            buffer.put(cell.key);
            buffer.put(cell.value);
        }
        return buffer.array();
    }

    static byte[] internalPayload(Page page) {
        List<InternalNode.Entry> entries = InternalNode.read(page);
        int size = 2;
        for (InternalNode.Entry entry : entries) {
            int keyLength = entry.separator == null ? 0 : entry.separator.length;
            size += 2 + 4 + keyLength;
        }
        ByteBuffer buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putShort((short) entries.size());
        for (InternalNode.Entry entry : entries) {
            byte[] key = entry.separator == null ? new byte[0] : entry.separator;
            buffer.putShort((short) key.length);
            buffer.putInt(entry.child);
            buffer.put(key);
        }
        return buffer.array();
    }

    static LeafImage leafImage(byte[] payload) {
        ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int sibling = buffer.getInt();
        int count = Short.toUnsignedInt(buffer.getShort());
        List<LeafNode.Cell> cells = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int keyLength = Short.toUnsignedInt(buffer.getShort());
            int valueLength = Short.toUnsignedInt(buffer.getShort());
            byte[] key = new byte[keyLength];
            byte[] value = new byte[valueLength];
            buffer.get(key);
            buffer.get(value);
            cells.add(new LeafNode.Cell(key, value));
        }
        if (buffer.hasRemaining()) {
            throw new CorruptionException("leaf redo record has trailing bytes");
        }
        return new LeafImage(sibling, cells);
    }

    static List<InternalNode.Entry> internalImage(byte[] payload) {
        ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int count = Short.toUnsignedInt(buffer.getShort());
        List<InternalNode.Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int keyLength = Short.toUnsignedInt(buffer.getShort());
            int child = buffer.getInt();
            byte[] key = new byte[keyLength];
            buffer.get(key);
            entries.add(new InternalNode.Entry(keyLength == 0 ? null : key, child));
        }
        if (buffer.hasRemaining()) {
            throw new CorruptionException("internal redo record has trailing bytes");
        }
        return entries;
    }

    /**
     * @return the record, or {@code null} when the bytes at {@code offset} are a torn tail
     */
    static WalRecord read(byte[] file, int offset) {
        if (file.length - offset < 4) {
            return null;
        }
        int recordBytes = ByteBuffer.wrap(file, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (recordBytes < MIN_BYTES || offset > file.length - recordBytes) {
            return null;
        }
        int actual = Checksums.crc32c(file, offset, recordBytes - 4);
        int expected = ByteBuffer.wrap(file, offset + recordBytes - 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        ByteBuffer header = ByteBuffer.wrap(file, offset, HEADER).order(ByteOrder.LITTLE_ENDIAN);
        header.getInt();
        int type = Short.toUnsignedInt(header.getShort());
        header.getShort();
        int pageId = header.getInt();
        long lsn = header.getLong();
        byte[] payload = new byte[recordBytes - MIN_BYTES];
        System.arraycopy(file, offset + HEADER, payload, 0, payload.length);
        if (actual != expected || lsn != offset) {
            return new WalRecord(-1, pageId, lsn, payload, recordBytes);
        }
        return new WalRecord(type, pageId, lsn, payload, recordBytes);
    }

    boolean intact() {
        return type > 0;
    }

    record LeafImage(int sibling, List<LeafNode.Cell> cells) {
    }
}
