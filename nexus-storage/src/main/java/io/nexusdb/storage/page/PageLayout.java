package io.nexusdb.storage.page;

/**
 * Fixed layout of format version 1. Multi-byte integers are little-endian.
 *
 * <p>Bytes {@code [0, 4092)} are covered by a CRC32C stored at byte 4092.
 */
public final class PageLayout {

    public static final int PAGE_SIZE = 4096;
    public static final int CHECKSUM_SIZE = 4;
    public static final int HEADER_SIZE = 32;
    public static final int CHECKSUM_OFFSET = PAGE_SIZE - CHECKSUM_SIZE;
    public static final int BODY_OFFSET = HEADER_SIZE;
    public static final int BODY_LIMIT = CHECKSUM_OFFSET;
    public static final int FORMAT_VERSION = 1;
    public static final String FILE_NAME = "pages.db";

    public static final int PAGE_ID = 0;
    public static final int PAGE_LSN = 4;
    public static final int TYPE = 12;
    public static final int FLAGS = 13;
    public static final int CELL_COUNT = 14;
    public static final int FREE_START = 16;
    public static final int FREE_END = 18;
    public static final int RIGHT_SIBLING = 20;

    public static final int META_MAGIC = 32;
    public static final int META_VERSION = 36;
    public static final int META_PAGE_SIZE = 38;
    public static final int META_PAGE_COUNT = 40;
    public static final int META_ROOT = 44;
    public static final int META_CHECKPOINT_LSN = 48;
    public static final int META_RESERVED = 56;

    private PageLayout() {
    }

    public static int bodySize() {
        return BODY_LIMIT - BODY_OFFSET;
    }
}
