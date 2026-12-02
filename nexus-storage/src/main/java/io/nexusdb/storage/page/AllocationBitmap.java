package io.nexusdb.storage.page;

/**
 * Bits in the body of the single format-version-1 bitmap page.
 * Bit 0 of the first body byte is page 0. A set bit means the page is allocated.
 */
final class AllocationBitmap {

    static final int CAPACITY = PageLayout.bodySize() * 8;

    private AllocationBitmap() {
    }

    static boolean isSet(Page page, int pageId) {
        int mask = mask(pageId);
        return (page.bytes()[byteOffset(pageId)] & mask) != 0;
    }

    static void set(Page page, int pageId) {
        int offset = byteOffset(pageId);
        page.bytes()[offset] = (byte) (page.bytes()[offset] | mask(pageId));
    }

    static void clear(Page page, int pageId) {
        int offset = byteOffset(pageId);
        page.bytes()[offset] = (byte) (page.bytes()[offset] & ~mask(pageId));
    }

    /**
     * @return the smallest clear page id at or after {@code startInclusive}, or {@code -1}
     */
    static int findFirstClear(Page page, int startInclusive) {
        if (startInclusive < 0 || startInclusive > CAPACITY) {
            throw new IllegalArgumentException("start " + startInclusive + " is outside the bitmap");
        }
        for (int pageId = startInclusive; pageId < CAPACITY; pageId++) {
            if (!isSet(page, pageId)) {
                return pageId;
            }
        }
        return -1;
    }

    static void setAll(Page page) {
        for (int pageId = 0; pageId < CAPACITY; pageId++) {
            set(page, pageId);
        }
    }

    private static int byteOffset(int pageId) {
        if (pageId < 0 || pageId >= CAPACITY) {
            throw new IllegalArgumentException("page id " + pageId + " is outside the bitmap");
        }
        return PageLayout.BODY_OFFSET + (pageId / 8);
    }

    private static int mask(int pageId) {
        byteOffset(pageId);
        return 1 << (pageId % 8);
    }
}
