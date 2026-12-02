package io.nexusdb.storage.page;

import io.nexusdb.common.Checksums;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * One 4096-byte page image. The instance is not safe for concurrent mutation.
 * {@code rightSibling} and {@code rootPageId} use {@code 0} to mean "none",
 * which is unambiguous because page 0 is the meta page.
 */
public final class Page {

    private final byte[] bytes;

    private Page(byte[] bytes) {
        this.bytes = bytes;
    }

    public static Page initialize(int pageId, PageType type) {
        if (pageId < 0) {
            throw new IllegalArgumentException("pageId must be >= 0");
        }
        Objects.requireNonNull(type, "type");
        Page page = new Page(new byte[PageLayout.PAGE_SIZE]);
        page.putInt(PageLayout.PAGE_ID, pageId);
        page.putLong(PageLayout.PAGE_LSN, 0L);
        page.bytes[PageLayout.TYPE] = type.code();
        page.putUnsignedShort(PageLayout.CELL_COUNT, 0);
        page.putUnsignedShort(PageLayout.FREE_START, PageLayout.BODY_OFFSET);
        page.putUnsignedShort(PageLayout.FREE_END, PageLayout.BODY_LIMIT);
        return page;
    }

    static Page wrapTrusted(byte[] bytes) {
        if (bytes.length != PageLayout.PAGE_SIZE) {
            throw new IllegalArgumentException("page image must be " + PageLayout.PAGE_SIZE + " bytes");
        }
        return new Page(bytes);
    }

    public Page copy() {
        return new Page(bytes.clone());
    }

    /**
     * Replaces this image with {@code source}. Both pages must already have the same id.
     */
    public void copyFrom(Page source) {
        Objects.requireNonNull(source, "source");
        if (source.pageId() != pageId()) {
            throw new IllegalArgumentException("page id " + source.pageId() + " does not match " + pageId());
        }
        System.arraycopy(source.bytes, 0, bytes, 0, bytes.length);
    }

    public int pageId() {
        return getInt(PageLayout.PAGE_ID);
    }

    public long pageLsn() {
        return getLong(PageLayout.PAGE_LSN);
    }

    public void setPageLsn(long pageLsn) {
        putLong(PageLayout.PAGE_LSN, pageLsn);
    }

    public PageType type() {
        PageType type = PageType.fromCode(bytes[PageLayout.TYPE] & 0xFF);
        if (type == null) {
            throw new IllegalArgumentException("unknown page type code " + (bytes[PageLayout.TYPE] & 0xFF));
        }
        return type;
    }

    public int flags() {
        return bytes[PageLayout.FLAGS] & 0xFF;
    }

    public void setFlags(int flags) {
        if (flags < 0 || flags > 0xFF) {
            throw new IllegalArgumentException("flags must fit in one byte");
        }
        bytes[PageLayout.FLAGS] = (byte) flags;
    }

    public int cellCount() {
        return getUnsignedShort(PageLayout.CELL_COUNT);
    }

    public void setCellCount(int cellCount) {
        putUnsignedShort(PageLayout.CELL_COUNT, cellCount);
    }

    public int freeStart() {
        return getUnsignedShort(PageLayout.FREE_START);
    }

    public void setFreeStart(int freeStart) {
        if (freeStart < PageLayout.BODY_OFFSET || freeStart > freeEnd()) {
            throw new IllegalArgumentException("freeStart " + freeStart + " is outside the free range");
        }
        putUnsignedShort(PageLayout.FREE_START, freeStart);
    }

    public int freeEnd() {
        return getUnsignedShort(PageLayout.FREE_END);
    }

    public void setFreeEnd(int freeEnd) {
        if (freeEnd < freeStart() || freeEnd > PageLayout.BODY_LIMIT) {
            throw new IllegalArgumentException("freeEnd " + freeEnd + " is outside the free range");
        }
        putUnsignedShort(PageLayout.FREE_END, freeEnd);
    }

    /**
     * @return sibling page id, or {@code 0} when the page has no right sibling
     */
    public int rightSibling() {
        return getInt(PageLayout.RIGHT_SIBLING);
    }

    public void setRightSibling(int rightSibling) {
        if (rightSibling < 0) {
            throw new IllegalArgumentException("rightSibling must be >= 0");
        }
        putInt(PageLayout.RIGHT_SIBLING, rightSibling);
    }

    public void putBody(int bodyOffset, byte[] source) {
        Objects.requireNonNull(source, "source");
        putBody(bodyOffset, source, 0, source.length);
    }

    public void putBody(int bodyOffset, byte[] source, int sourceOffset, int length) {
        Objects.requireNonNull(source, "source");
        int absolute = absoluteBodyOffset(bodyOffset, length);
        if (sourceOffset < 0 || length > source.length - sourceOffset) {
            throw new IllegalArgumentException("source range is outside the array");
        }
        System.arraycopy(source, sourceOffset, bytes, absolute, length);
    }

    public byte[] getBody(int bodyOffset, int length) {
        int absolute = absoluteBodyOffset(bodyOffset, length);
        return Arrays.copyOfRange(bytes, absolute, absolute + length);
    }

    void checkTreeHeader() {
        PageType pageType = type();
        if (pageType != PageType.LEAF && pageType != PageType.INTERNAL) {
            throw new IllegalArgumentException("tree page has type " + pageType);
        }
        int start = freeStart();
        int end = freeEnd();
        if (start < PageLayout.BODY_OFFSET || end > PageLayout.BODY_LIMIT || start > end) {
            throw new IllegalArgumentException("free space [" + start + ", " + end + ") is invalid");
        }
        if (pageId() < 0) {
            throw new IllegalArgumentException("pageId must be >= 0");
        }
        if (rightSibling() < 0) {
            throw new IllegalArgumentException("rightSibling must be >= 0");
        }
    }

    byte[] bytes() {
        return bytes;
    }

    void stampChecksum() {
        int crc = Checksums.crc32c(bytes, 0, PageLayout.CHECKSUM_OFFSET);
        putInt(PageLayout.CHECKSUM_OFFSET, crc);
    }

    boolean hasValidChecksum() {
        int actual = getInt(PageLayout.CHECKSUM_OFFSET);
        int expected = Checksums.crc32c(bytes, 0, PageLayout.CHECKSUM_OFFSET);
        return actual == expected;
    }

    private int absoluteBodyOffset(int bodyOffset, int length) {
        if (bodyOffset < 0 || length < 0 || bodyOffset > PageLayout.bodySize() || length > PageLayout.bodySize() - bodyOffset) {
            throw new IllegalArgumentException("body range is outside the page body");
        }
        return PageLayout.BODY_OFFSET + bodyOffset;
    }

    private int getInt(int offset) {
        return buffer().getInt(offset);
    }

    private long getLong(int offset) {
        return buffer().getLong(offset);
    }

    private int getUnsignedShort(int offset) {
        return Short.toUnsignedInt(buffer().getShort(offset));
    }

    private void putInt(int offset, int value) {
        buffer().putInt(offset, value);
    }

    private void putLong(int offset, long value) {
        buffer().putLong(offset, value);
    }

    private void putUnsignedShort(int offset, int value) {
        if (value < 0 || value > 0xFFFF) {
            throw new IllegalArgumentException("value " + value + " does not fit in an unsigned short");
        }
        buffer().putShort(offset, (short) value);
    }

    private ByteBuffer buffer() {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
}
