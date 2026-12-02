package io.nexusdb.storage.btree;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageLayout;
import io.nexusdb.storage.page.PageType;
import java.util.ArrayList;
import java.util.List;

/**
 * A leaf cell is a key and a value, packed from the end of the page.
 * The slot directory stores the absolute offset of each cell.
 */
public final class LeafNode {

    private LeafNode() {
    }

    public static final class Cell {
        public final byte[] key;
        public final byte[] value;

        public Cell(byte[] key, byte[] value) {
            this.key = key;
            this.value = value;
        }
    }

    static int used(List<Cell> cells) {
        int bytes = 0;
        for (Cell cell : cells) {
            bytes += NodeLayout.leafCellBytes(cell.key.length, cell.value.length);
        }
        return bytes;
    }

    static boolean fits(List<Cell> cells) {
        return used(cells) <= PageLayout.bodySize();
    }

    /**
     * @return a cut with both sides non-empty and able to fit, or {@code -1}
     */
    static int splitIndex(List<Cell> cells, boolean requireHalf) {
        int best = -1;
        int bestGap = Integer.MAX_VALUE;
        for (int cut = 1; cut < cells.size(); cut++) {
            List<Cell> left = cells.subList(0, cut);
            List<Cell> right = cells.subList(cut, cells.size());
            if (!fits(left) || !fits(right)) {
                continue;
            }
            int leftBytes = used(left);
            int rightBytes = used(right);
            if (requireHalf && (leftBytes < NodeLayout.MIN_USED || rightBytes < NodeLayout.MIN_USED)) {
                continue;
            }
            int gap = Math.abs(leftBytes - rightBytes);
            if (gap < bestGap) {
                bestGap = gap;
                best = cut;
            }
        }
        return best;
    }

    static int search(List<Cell> cells, byte[] key) {
        int low = 0;
        int high = cells.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (UnsignedBytes.compare(cells.get(mid).key, key) < 0) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return low;
    }

    public static List<Cell> read(Page page) {
        if (page.type() != PageType.LEAF) {
            throw new CorruptionException("page " + page.pageId() + " is not a leaf");
        }
        int count = page.cellCount();
        int directoryEnd = PageLayout.BODY_OFFSET + count * NodeLayout.SLOT_BYTES;
        if (directoryEnd > PageLayout.BODY_LIMIT) {
            throw new CorruptionException("leaf " + page.pageId() + " slot directory does not fit");
        }
        List<Cell> cells = new ArrayList<>(count);
        byte[] previous = null;
        for (int i = 0; i < count; i++) {
            int slot = PageLayout.BODY_OFFSET + i * NodeLayout.SLOT_BYTES;
            int offset = PageBytes.getUnsignedShort(page, slot);
            Cell cell = readCell(page, offset, directoryEnd);
            if (previous != null && UnsignedBytes.compare(previous, cell.key) >= 0) {
                throw new CorruptionException("leaf " + page.pageId() + " keys are not strictly increasing");
            }
            previous = cell.key;
            cells.add(cell);
        }
        return cells;
    }

    public static void write(Page page, List<Cell> cells) {
        if (page.type() != PageType.LEAF) {
            throw new IllegalArgumentException("page " + page.pageId() + " is not a leaf");
        }
        if (!fits(cells)) {
            throw new IllegalArgumentException("leaf cells do not fit on page " + page.pageId());
        }
        int count = cells.size();
        int[] offsets = new int[count];
        int end = PageLayout.BODY_LIMIT;
        for (int i = count - 1; i >= 0; i--) {
            Cell cell = cells.get(i);
            end -= NodeLayout.LEAF_PREFIX + cell.key.length + cell.value.length;
            offsets[i] = end;
        }
        page.putBody(0, new byte[PageLayout.bodySize()]);
        for (int i = 0; i < count; i++) {
            writeCell(page, offsets[i], cells.get(i));
            PageBytes.putUnsignedShort(page, PageLayout.BODY_OFFSET + i * NodeLayout.SLOT_BYTES, offsets[i]);
        }
        page.setCellCount(count);
        page.setFreeEnd(PageLayout.BODY_LIMIT);
        page.setFreeStart(PageLayout.BODY_OFFSET + count * NodeLayout.SLOT_BYTES);
        page.setFreeEnd(end);
    }

    private static Cell readCell(Page page, int offset, int directoryEnd) {
        if (offset < directoryEnd || offset > PageLayout.BODY_LIMIT - NodeLayout.LEAF_PREFIX) {
            throw new CorruptionException("leaf " + page.pageId() + " cell offset " + offset + " is outside the payload");
        }
        int keyLength = PageBytes.getUnsignedShort(page, offset);
        int valueLength = PageBytes.getUnsignedShort(page, offset + 2);
        int payload = offset + NodeLayout.LEAF_PREFIX;
        if (keyLength < 1 || keyLength > NodeLayout.MAX_KEY_LENGTH
                || valueLength > NodeLayout.MAX_VALUE_LENGTH
                || payload + keyLength + valueLength > PageLayout.BODY_LIMIT) {
            throw new CorruptionException("leaf " + page.pageId() + " cell length is invalid");
        }
        byte[] key = page.getBody(payload - PageLayout.BODY_OFFSET, keyLength);
        byte[] value = page.getBody(payload + keyLength - PageLayout.BODY_OFFSET, valueLength);
        return new Cell(key, value);
    }

    private static void writeCell(Page page, int offset, Cell cell) {
        int size = NodeLayout.LEAF_PREFIX + cell.key.length + cell.value.length;
        byte[] encoded = new byte[size];
        encoded[0] = (byte) cell.key.length;
        encoded[1] = (byte) (cell.key.length >>> 8);
        encoded[2] = (byte) cell.value.length;
        encoded[3] = (byte) (cell.value.length >>> 8);
        System.arraycopy(cell.key, 0, encoded, NodeLayout.LEAF_PREFIX, cell.key.length);
        System.arraycopy(cell.value, 0, encoded, NodeLayout.LEAF_PREFIX + cell.key.length, cell.value.length);
        page.putBody(offset - PageLayout.BODY_OFFSET, encoded);
    }
}
