package io.nexusdb.storage.page;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PageTest {

    @Test
    void headerFieldsRoundTrip() {
        Page page = Page.initialize(2, PageType.LEAF);
        page.setPageLsn(Long.MIN_VALUE);
        page.setFlags(0xAB);
        page.setCellCount(65535);
        page.setRightSibling(4);
        page.setFreeEnd(100);
        page.setFreeStart(40);

        assertEquals(2, page.pageId());
        assertEquals(Long.MIN_VALUE, page.pageLsn());
        assertEquals(PageType.LEAF, page.type());
        assertEquals(0xAB, page.flags());
        assertEquals(65535, page.cellCount());
        assertEquals(4, page.rightSibling());
        assertEquals(40, page.freeStart());
        assertEquals(100, page.freeEnd());
    }

    @Test
    void bodyHoldsEveryByteValue() {
        Page page = Page.initialize(2, PageType.INTERNAL);
        byte[] payload = new byte[PageLayout.bodySize()];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }
        page.putBody(0, payload);
        page.stampChecksum();

        assertArrayEquals(payload, page.getBody(0, payload.length));
        assertTrue(page.hasValidChecksum());
        page.bytes()[PageLayout.BODY_OFFSET] ^= 0x01;
        assertTrue(!page.hasValidChecksum());
    }

    @Test
    void bodyRangeMustStayInsideThePage() {
        Page page = Page.initialize(2, PageType.LEAF);
        assertThrows(IllegalArgumentException.class, () -> page.putBody(-1, new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> page.putBody(PageLayout.bodySize(), new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> page.setFreeStart(0));
        assertThrows(IllegalArgumentException.class, () -> page.setRightSibling(-1));
        assertThrows(IllegalArgumentException.class, () -> page.setCellCount(65536));
    }
}
