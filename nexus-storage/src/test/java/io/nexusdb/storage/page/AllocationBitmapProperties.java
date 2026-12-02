package io.nexusdb.storage.page;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.BitSet;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

class AllocationBitmapProperties {

    @Property
    void setAndClearRoundTrip(@ForAll("pageIds") int pageId) {
        Page page = Page.initialize(1, PageType.BITMAP);
        assertFalse(AllocationBitmap.isSet(page, pageId));
        AllocationBitmap.set(page, pageId);
        assertEquals(true, AllocationBitmap.isSet(page, pageId));
        AllocationBitmap.clear(page, pageId);
        assertFalse(AllocationBitmap.isSet(page, pageId));
    }

    @Property(tries = 100)
    void matchesABitSet(@ForAll @Size(max = 40) List<@IntRange(min = 0, max = 500) Integer> allocated) {
        Page page = Page.initialize(1, PageType.BITMAP);
        BitSet expected = new BitSet();
        for (int pageId : allocated) {
            AllocationBitmap.set(page, pageId);
            expected.set(pageId);
        }
        for (int pageId = 0; pageId <= 500; pageId++) {
            assertEquals(expected.get(pageId), AllocationBitmap.isSet(page, pageId));
        }
        int found = AllocationBitmap.findFirstClear(page, 0);
        int oracle = expected.nextClearBit(0);
        int expectedId = oracle >= AllocationBitmap.CAPACITY ? -1 : oracle;
        assertEquals(expectedId, found);
    }

    @Provide
    public Arbitrary<Integer> pageIds() {
        return Arbitraries.integers().between(0, AllocationBitmap.CAPACITY - 1);
    }
}
