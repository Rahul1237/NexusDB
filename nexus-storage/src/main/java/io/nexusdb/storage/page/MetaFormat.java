package io.nexusdb.storage.page;

import io.nexusdb.common.CorruptionException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Meta-page body. Page 0 uses the common header plus these fields.
 */
final class MetaFormat {

    private static final byte MAGIC_N = 'N';
    private static final byte MAGIC_X = 'X';
    private static final byte MAGIC_D = 'D';
    private static final byte MAGIC_B = 'B';

    private MetaFormat() {
    }

    static void initialize(Page page, int pageCount) {
        byte[] bytes = page.bytes();
        bytes[PageLayout.META_MAGIC] = MAGIC_N;
        bytes[PageLayout.META_MAGIC + 1] = MAGIC_X;
        bytes[PageLayout.META_MAGIC + 2] = MAGIC_D;
        bytes[PageLayout.META_MAGIC + 3] = MAGIC_B;
        putUnsignedShort(bytes, PageLayout.META_VERSION, PageLayout.FORMAT_VERSION);
        putUnsignedShort(bytes, PageLayout.META_PAGE_SIZE, PageLayout.PAGE_SIZE);
        putInt(bytes, PageLayout.META_PAGE_COUNT, pageCount);
        putInt(bytes, PageLayout.META_ROOT, 0);
        putLong(bytes, PageLayout.META_CHECKPOINT_LSN, 0L);
        bytes[PageLayout.META_RESERVED] = 0;
    }

    static void validate(Page page, long fileSize, String file) {
        if (page.pageId() != 0 || page.type() != PageType.META) {
            throw new CorruptionException("page 0 is not a meta page in " + file);
        }
        byte[] bytes = page.bytes();
        if (bytes[PageLayout.META_MAGIC] != MAGIC_N
                || bytes[PageLayout.META_MAGIC + 1] != MAGIC_X
                || bytes[PageLayout.META_MAGIC + 2] != MAGIC_D
                || bytes[PageLayout.META_MAGIC + 3] != MAGIC_B) {
            throw new CorruptionException("bad magic in " + file);
        }
        int version = getUnsignedShort(bytes, PageLayout.META_VERSION);
        if (version != PageLayout.FORMAT_VERSION) {
            throw new CorruptionException("unsupported format version " + version + " in " + file);
        }
        int pageSize = getUnsignedShort(bytes, PageLayout.META_PAGE_SIZE);
        if (pageSize != PageLayout.PAGE_SIZE) {
            throw new CorruptionException("unsupported page size " + pageSize + " in " + file);
        }
        int pageCount = pageCount(page);
        if (pageCount < 2 || pageCount > AllocationBitmap.CAPACITY) {
            throw new CorruptionException("page count " + pageCount + " is invalid in " + file);
        }
        if ((long) pageCount * PageLayout.PAGE_SIZE != fileSize) {
            throw new CorruptionException(
                    "file length " + fileSize + " does not match page count " + pageCount + " in " + file);
        }
        if (bytes[PageLayout.META_RESERVED] != 0) {
            throw new CorruptionException("reserved meta byte is not zero in " + file);
        }
        if (root(page) < 0) {
            throw new CorruptionException("root page id is negative in " + file);
        }
    }

    static int pageCount(Page page) {
        return getInt(page.bytes(), PageLayout.META_PAGE_COUNT);
    }

    static void setPageCount(Page page, int pageCount) {
        putInt(page.bytes(), PageLayout.META_PAGE_COUNT, pageCount);
    }

    static int root(Page page) {
        return getInt(page.bytes(), PageLayout.META_ROOT);
    }

    static void setRoot(Page page, int rootPageId) {
        putInt(page.bytes(), PageLayout.META_ROOT, rootPageId);
    }

    static long checkpointLsn(Page page) {
        return getLong(page.bytes(), PageLayout.META_CHECKPOINT_LSN);
    }

    static void setCheckpointLsn(Page page, long checkpointLsn) {
        putLong(page.bytes(), PageLayout.META_CHECKPOINT_LSN, checkpointLsn);
    }

    private static int getInt(byte[] bytes, int offset) {
        return buffer(bytes).getInt(offset);
    }

    private static long getLong(byte[] bytes, int offset) {
        return buffer(bytes).getLong(offset);
    }

    private static int getUnsignedShort(byte[] bytes, int offset) {
        return Short.toUnsignedInt(buffer(bytes).getShort(offset));
    }

    private static void putInt(byte[] bytes, int offset, int value) {
        buffer(bytes).putInt(offset, value);
    }

    private static void putLong(byte[] bytes, int offset, long value) {
        buffer(bytes).putLong(offset, value);
    }

    private static void putUnsignedShort(byte[] bytes, int offset, int value) {
        buffer(bytes).putShort(offset, (short) value);
    }

    private static ByteBuffer buffer(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
}
