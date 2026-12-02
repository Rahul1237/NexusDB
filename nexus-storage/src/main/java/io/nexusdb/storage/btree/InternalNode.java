package io.nexusdb.storage.btree;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageLayout;
import io.nexusdb.storage.page.PageType;
import java.util.ArrayList;
import java.util.List;

/**
 * An internal page stores a leftmost child and then separator/child pairs.
 * The first cell has a zero key length. Later separators are the smallest key in that child.
 */
public final class InternalNode {

    private InternalNode() {
    }

    public static final class Entry {
        public final byte[] separator;
        public final int child;

        public Entry(byte[] separator, int child) {
            this.separator = separator;
            this.child = child;
        }
    }

    static int used(List<Entry> entries) {
        int bytes = 0;
        for (Entry entry : entries) {
            int keyLength = entry.separator == null ? 0 : entry.separator.length;
            bytes += NodeLayout.internalCellBytes(keyLength);
        }
        return bytes;
    }

    static boolean fits(List<Entry> entries) {
        return used(entries) <= PageLayout.bodySize();
    }

    static int splitIndex(List<Entry> entries, boolean requireHalf) {
        int best = -1;
        int bestGap = Integer.MAX_VALUE;
        for (int cut = 1; cut < entries.size(); cut++) {
            List<Entry> left = entries.subList(0, cut);
            List<Entry> right = rightOf(entries, cut);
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

    static List<Entry> rightOf(List<Entry> entries, int cut) {
        List<Entry> right = new ArrayList<>();
        right.add(new Entry(null, entries.get(cut).child));
        for (int i = cut + 1; i < entries.size(); i++) {
            right.add(entries.get(i));
        }
        return right;
    }

    static int child(Page page, byte[] key) {
        List<Entry> entries = read(page);
        int child = entries.get(0).child;
        for (int i = 1; i < entries.size(); i++) {
            if (UnsignedBytes.compare(entries.get(i).separator, key) <= 0) {
                child = entries.get(i).child;
            } else {
                break;
            }
        }
        return child;
    }

    static int childIndex(List<Entry> entries, int child) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).child == child) {
                return i;
            }
        }
        throw new CorruptionException("child page " + child + " is missing from its parent");
    }

    public static List<Entry> read(Page page) {
        if (page.type() != PageType.INTERNAL) {
            throw new CorruptionException("page " + page.pageId() + " is not an internal node");
        }
        int count = page.cellCount();
        if (count < 1) {
            throw new CorruptionException("internal page " + page.pageId() + " has no children");
        }
        int directoryEnd = PageLayout.BODY_OFFSET + count * NodeLayout.SLOT_BYTES;
        if (directoryEnd > PageLayout.BODY_LIMIT) {
            throw new CorruptionException("internal page " + page.pageId() + " slot directory does not fit");
        }
        List<Entry> entries = new ArrayList<>(count);
        byte[] previous = null;
        for (int i = 0; i < count; i++) {
            int slot = PageLayout.BODY_OFFSET + i * NodeLayout.SLOT_BYTES;
            int offset = PageBytes.getUnsignedShort(page, slot);
            Entry entry = readEntry(page, offset, directoryEnd);
            if (i == 0 && entry.separator != null) {
                throw new CorruptionException("internal page " + page.pageId() + " is missing its leftmost child");
            }
            if (i > 0 && entry.separator == null) {
                throw new CorruptionException("internal page " + page.pageId() + " has an empty separator");
            }
            if (previous != null && UnsignedBytes.compare(previous, entry.separator) >= 0) {
                throw new CorruptionException("internal page " + page.pageId() + " separators are not strictly increasing");
            }
            if (entry.separator != null) {
                previous = entry.separator;
            }
            entries.add(entry);
        }
        return entries;
    }

    public static void write(Page page, List<Entry> entries) {
        if (page.type() != PageType.INTERNAL) {
            throw new IllegalArgumentException("page " + page.pageId() + " is not an internal node");
        }
        if (entries.isEmpty() || entries.get(0).separator != null) {
            throw new IllegalArgumentException("internal page needs a leftmost child");
        }
        for (int i = 1; i < entries.size(); i++) {
            byte[] separator = entries.get(i).separator;
            if (separator == null || separator.length == 0 || separator.length > NodeLayout.MAX_KEY_LENGTH) {
                throw new IllegalArgumentException("internal separator length is invalid");
            }
        }
        if (!fits(entries)) {
            throw new IllegalArgumentException("internal cells do not fit on page " + page.pageId());
        }
        int count = entries.size();
        int[] offsets = new int[count];
        int end = PageLayout.BODY_LIMIT;
        for (int i = count - 1; i >= 0; i--) {
            int keyLength = entries.get(i).separator == null ? 0 : entries.get(i).separator.length;
            end -= NodeLayout.INTERNAL_PREFIX + keyLength;
            offsets[i] = end;
        }
        page.putBody(0, new byte[PageLayout.bodySize()]);
        for (int i = 0; i < count; i++) {
            writeEntry(page, offsets[i], entries.get(i));
            PageBytes.putUnsignedShort(page, PageLayout.BODY_OFFSET + i * NodeLayout.SLOT_BYTES, offsets[i]);
        }
        page.setCellCount(count);
        page.setFreeEnd(PageLayout.BODY_LIMIT);
        page.setFreeStart(PageLayout.BODY_OFFSET + count * NodeLayout.SLOT_BYTES);
        page.setFreeEnd(end);
    }

    private static Entry readEntry(Page page, int offset, int directoryEnd) {
        if (offset < directoryEnd || offset > PageLayout.BODY_LIMIT - NodeLayout.INTERNAL_PREFIX) {
            throw new CorruptionException("internal page " + page.pageId() + " cell offset " + offset + " is outside the payload");
        }
        int keyLength = PageBytes.getUnsignedShort(page, offset);
        int child = PageBytes.getInt(page, offset + 2);
        if (child <= 1) {
            throw new CorruptionException("internal page " + page.pageId() + " points at page " + child);
        }
        if (keyLength == 0) {
            return new Entry(null, child);
        }
        if (keyLength > NodeLayout.MAX_KEY_LENGTH || offset + NodeLayout.INTERNAL_PREFIX + keyLength > PageLayout.BODY_LIMIT) {
            throw new CorruptionException("internal page " + page.pageId() + " separator length is invalid");
        }
        byte[] key = page.getBody(offset + NodeLayout.INTERNAL_PREFIX - PageLayout.BODY_OFFSET, keyLength);
        return new Entry(key, child);
    }

    private static void writeEntry(Page page, int offset, Entry entry) {
        if (entry.child <= 1) {
            throw new IllegalArgumentException("child page " + entry.child + " is not a tree page");
        }
        int keyLength = entry.separator == null ? 0 : entry.separator.length;
        byte[] encoded = new byte[NodeLayout.INTERNAL_PREFIX + keyLength];
        encoded[0] = (byte) keyLength;
        encoded[1] = (byte) (keyLength >>> 8);
        encoded[2] = (byte) entry.child;
        encoded[3] = (byte) (entry.child >>> 8);
        encoded[4] = (byte) (entry.child >>> 16);
        encoded[5] = (byte) (entry.child >>> 24);
        if (entry.separator != null) {
            System.arraycopy(entry.separator, 0, encoded, NodeLayout.INTERNAL_PREFIX, entry.separator.length);
        }
        page.putBody(offset - PageLayout.BODY_OFFSET, encoded);
    }
}
