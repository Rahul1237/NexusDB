package io.nexusdb.storage.btree;

import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageLayout;

final class PageBytes {

    private PageBytes() {
    }

    static int getUnsignedShort(Page page, int absolute) {
        byte[] encoded = page.getBody(absolute - PageLayout.BODY_OFFSET, 2);
        return (encoded[0] & 0xFF) | ((encoded[1] & 0xFF) << 8);
    }

    static void putUnsignedShort(Page page, int absolute, int value) {
        if (value < 0 || value > 0xFFFF) {
            throw new IllegalArgumentException("value " + value + " does not fit in an unsigned short");
        }
        page.putBody(absolute - PageLayout.BODY_OFFSET, new byte[] {(byte) value, (byte) (value >>> 8)});
    }

    static int getInt(Page page, int absolute) {
        byte[] encoded = page.getBody(absolute - PageLayout.BODY_OFFSET, 4);
        return (encoded[0] & 0xFF)
                | ((encoded[1] & 0xFF) << 8)
                | ((encoded[2] & 0xFF) << 16)
                | ((encoded[3] & 0xFF) << 24);
    }

    static void putInt(Page page, int absolute, int value) {
        page.putBody(absolute - PageLayout.BODY_OFFSET, new byte[] {
            (byte) value,
            (byte) (value >>> 8),
            (byte) (value >>> 16),
            (byte) (value >>> 24)
        });
    }
}
