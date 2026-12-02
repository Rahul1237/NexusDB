package io.nexusdb.storage.btree;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * B+ tree over a {@link PageStore}, cached by a {@link BufferPool}.
 *
 * <p>Keys sort as unsigned bytes. An empty key is rejected. An empty value is a stored key.
 * Replacing a key leaves one cell. Gets and scans share the read lock. A put, delete, or
 * compare-and-set holds the write lock for the whole call. When a {@link RedoLog} is installed,
 * a mutation is journaled before its pages are published. Without one, a crash can tear a split.
 */
public final class BplusTree {

    public static final int MAX_KEY_LENGTH = NodeLayout.MAX_KEY_LENGTH;
    public static final int MAX_VALUE_LENGTH = NodeLayout.MAX_VALUE_LENGTH;

    private final PageStore store;
    private final BufferPool pool;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final RedoLog redoLog;

    private BplusTree(PageStore store, BufferPool pool, RedoLog redoLog) {
        this.store = store;
        this.pool = pool;
        this.redoLog = redoLog;
        if (store.rootPageId() == 0) {
            Page root = store.allocate(PageType.LEAF);
            store.setRootPageId(root.pageId());
        }
    }

    public static BplusTree open(PageStore store, BufferPool pool) {
        return open(store, pool, null);
    }

    public static BplusTree open(PageStore store, BufferPool pool, RedoLog redoLog) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(pool, "pool");
        return new BplusTree(store, pool, redoLog);
    }

    /**
     * One stored pair. The arrays are copies.
     */
    public record Entry(byte[] key, byte[] value) {
        public Entry {
            key = key.clone();
            value = value.clone();
        }
    }

    public void put(byte[] key, byte[] value) {
        byte[] storedKey = copyKey(key);
        byte[] storedValue = copyValue(value);
        lockWrite();
        try {
            Edit edit = new Edit(store.rootPageId());
            List<Integer> path = pathTo(edit, storedKey);
            Page leaf = page(edit, path.get(path.size() - 1));
            List<LeafNode.Cell> cells = new ArrayList<>(LeafNode.read(leaf));
            int index = LeafNode.search(cells, storedKey);
            if (index < cells.size() && UnsignedBytes.compare(cells.get(index).key, storedKey) == 0) {
                cells.set(index, new LeafNode.Cell(storedKey, storedValue));
            } else {
                cells.add(index, new LeafNode.Cell(storedKey, storedValue));
            }
            if (LeafNode.fits(cells)) {
                LeafNode.write(leaf, cells);
                edit.dirty.put(leaf.pageId(), leaf);
            } else {
                splitLeaf(edit, path, leaf, cells);
            }
            install(edit);
        } finally {
            unlockWrite();
        }
    }

    public Optional<byte[]> get(byte[] key) {
        byte[] storedKey = copyKey(key);
        lockRead();
        try {
            Edit edit = new Edit(store.rootPageId());
            Page leaf = page(edit, pathTo(edit, storedKey).getLast());
            List<LeafNode.Cell> cells = LeafNode.read(leaf);
            int index = LeafNode.search(cells, storedKey);
            if (index < cells.size() && UnsignedBytes.compare(cells.get(index).key, storedKey) == 0) {
                return Optional.of(cells.get(index).value.clone());
            }
            return Optional.empty();
        } finally {
            unlockRead();
        }
    }

    /**
     * @return {@code true} when a cell was removed
     */
    public boolean delete(byte[] key) {
        byte[] storedKey = copyKey(key);
        lockWrite();
        try {
            Edit edit = new Edit(store.rootPageId());
            List<Integer> path = pathTo(edit, storedKey);
            Page leaf = page(edit, path.get(path.size() - 1));
            List<LeafNode.Cell> cells = new ArrayList<>(LeafNode.read(leaf));
            int index = LeafNode.search(cells, storedKey);
            if (index >= cells.size() || UnsignedBytes.compare(cells.get(index).key, storedKey) != 0) {
                return false;
            }
            cells.remove(index);
            LeafNode.write(leaf, cells);
            edit.dirty.put(leaf.pageId(), leaf);
            repair(edit, path, path.size() - 1);
            install(edit);
            return true;
        } finally {
            unlockWrite();
        }
    }

    /**
     * Forward scan. A null bound is open. {@code start} is inclusive and {@code end} is exclusive.
     * The read lock is held until the list is returned, so a writer waits for the whole scan.
     */
    public List<Entry> scan(byte[] startInclusive, byte[] endExclusive, int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0");
        }
        byte[] start = startInclusive == null ? null : copyBound(startInclusive);
        byte[] end = endExclusive == null ? null : copyBound(endExclusive);
        if (limit == 0 || (start != null && end != null && UnsignedBytes.compare(start, end) >= 0)) {
            return List.of();
        }
        lockRead();
        try {
            Edit edit = new Edit(store.rootPageId());
            int pageId = start == null ? leftmostLeaf(edit) : pathTo(edit, start).getLast();
            List<Entry> entries = new ArrayList<>();
            while (pageId != 0 && entries.size() < limit) {
                Page leaf = page(edit, pageId);
                if (leaf.type() != PageType.LEAF) {
                    throw new CorruptionException("right sibling " + pageId + " is not a leaf");
                }
                for (LeafNode.Cell cell : LeafNode.read(leaf)) {
                    if (start != null && UnsignedBytes.compare(cell.key, start) < 0) {
                        continue;
                    }
                    if (end != null && UnsignedBytes.compare(cell.key, end) >= 0) {
                        return List.copyOf(entries);
                    }
                    entries.add(new Entry(cell.key, cell.value));
                    if (entries.size() == limit) {
                        return List.copyOf(entries);
                    }
                }
                pageId = leaf.rightSibling();
            }
            return List.copyOf(entries);
        } finally {
            unlockRead();
        }
    }

    /**
     * @param expected current value, or {@code null} when the key must be absent
     * @param update new value, or {@code null} to delete the key
     * @return {@code true} when the observed value matched and the tree now has {@code update}
     * The write lock is taken before {@code get} reads, because a read lock cannot be upgraded.
     */
    public boolean compareAndSet(byte[] key, byte[] expected, byte[] update) {
        if (expected != null && expected.length > MAX_VALUE_LENGTH) {
            throw new IllegalArgumentException("value length must be 0 to " + MAX_VALUE_LENGTH + " bytes");
        }
        lockWrite();
        try {
            Optional<byte[]> current = get(key);
            if (!sameValue(current, expected)) {
                return false;
            }
            if (update == null) {
                if (current.isPresent()) {
                    delete(key);
                }
            } else {
                put(key, update);
            }
            return true;
        } finally {
            unlockWrite();
        }
    }

    private static boolean sameValue(Optional<byte[]> current, byte[] expected) {
        if (expected == null) {
            return current.isEmpty();
        }
        return current.isPresent() && java.util.Arrays.equals(current.get(), expected);
    }

    private Page allocate(Edit edit, PageType type) {
        Page page = store.allocate(type);
        edit.allocated.add(page.pageId());
        return page;
    }

    void checkInvariants() {
        lockRead();
        try {
            Edit edit = new Edit(store.rootPageId());
            List<Integer> leaves = new ArrayList<>();
            walk(edit, edit.rootId, true, leaves, new ArrayList<>());
            int linked = leftmostLeaf(edit);
            List<Integer> chain = new ArrayList<>();
            while (linked != 0) {
                if (chain.contains(linked)) {
                    throw new IllegalStateException("leaf sibling cycle at page " + linked);
                }
                chain.add(linked);
                linked = page(edit, linked).rightSibling();
            }
            if (!leaves.equals(chain)) {
                throw new IllegalStateException("leaf sibling chain " + chain + " does not match the tree " + leaves);
            }
            byte[] previous = null;
            for (int leafId : chain) {
                for (LeafNode.Cell cell : LeafNode.read(page(edit, leafId))) {
                    if (previous != null && UnsignedBytes.compare(previous, cell.key) >= 0) {
                        throw new IllegalStateException("keys are out of order at leaf " + leafId);
                    }
                    previous = cell.key;
                }
            }
        } finally {
            unlockRead();
        }
    }

    PageType rootType() {
        lockRead();
        try {
            Edit edit = new Edit(store.rootPageId());
            return page(edit, edit.rootId).type();
        } finally {
            unlockRead();
        }
    }

    void runWithReadLock(Runnable action) {
        lockRead();
        try {
            action.run();
        } finally {
            unlockRead();
        }
    }

    boolean tryLockWrite() {
        return lock.writeLock().tryLock();
    }

    void unlockWriteForTest() {
        unlockWrite();
    }

    boolean writeLocked() {
        return lock.isWriteLocked();
    }

    private void lockRead() {
        lock.readLock().lock();
    }

    private void unlockRead() {
        lock.readLock().unlock();
    }

    private void lockWrite() {
        lock.writeLock().lock();
    }

    private void unlockWrite() {
        lock.writeLock().unlock();
    }

    private void walk(Edit edit, int pageId, boolean root, List<Integer> leaves, List<Integer> stack) {
        if (stack.contains(pageId)) {
            throw new IllegalStateException("cycle at page " + pageId);
        }
        if (stack.size() > 64) {
            throw new IllegalStateException("tree taller than 64");
        }
        stack.add(pageId);
        Page page = page(edit, pageId);
        if (page.type() == PageType.LEAF) {
            List<LeafNode.Cell> cells = LeafNode.read(page);
            if (!root && cells.isEmpty()) {
                throw new IllegalStateException("non-root leaf " + pageId + " is empty");
            }
            leaves.add(pageId);
            stack.remove(stack.size() - 1);
            return;
        }
        List<InternalNode.Entry> entries = InternalNode.read(page);
        if (entries.size() < 2) {
            throw new IllegalStateException("internal page " + pageId + " has " + entries.size() + " children");
        }
        byte[] previous = null;
        for (int i = 0; i < entries.size(); i++) {
            InternalNode.Entry entry = entries.get(i);
            if (i > 0) {
                byte[] smallest = smallestKey(edit, entry.child);
                if (smallest == null || UnsignedBytes.compare(entry.separator, smallest) != 0) {
                    throw new IllegalStateException(
                            "separator on page " + pageId + " does not match child " + entry.child);
                }
                if (previous != null && UnsignedBytes.compare(previous, entry.separator) >= 0) {
                    throw new IllegalStateException("separators on page " + pageId + " are not increasing");
                }
                previous = entry.separator;
            }
            walk(edit, entry.child, false, leaves, stack);
        }
        stack.remove(stack.size() - 1);
    }

    private byte[] smallestKey(Edit edit, int pageId) {
        Page page = page(edit, pageId);
        if (page.type() == PageType.LEAF) {
            List<LeafNode.Cell> cells = LeafNode.read(page);
            return cells.isEmpty() ? null : cells.get(0).key;
        }
        return smallestKey(edit, InternalNode.read(page).get(0).child);
    }

    private void splitLeaf(Edit edit, List<Integer> path, Page leaf, List<LeafNode.Cell> cells) {
        int cut = LeafNode.splitIndex(cells, false);
        if (cut < 0) {
            throw new IllegalStateException("leaf " + leaf.pageId() + " has no fitting split");
        }
        List<LeafNode.Cell> left = new ArrayList<>(cells.subList(0, cut));
        List<LeafNode.Cell> right = new ArrayList<>(cells.subList(cut, cells.size()));
        Page rightPage = allocate(edit, PageType.LEAF);
        rightPage.setRightSibling(leaf.rightSibling());
        LeafNode.write(rightPage, right);
        LeafNode.write(leaf, left);
        leaf.setRightSibling(rightPage.pageId());
        edit.dirty.put(leaf.pageId(), leaf);
        edit.dirty.put(rightPage.pageId(), rightPage);
        insertSeparator(edit, path, path.size() - 2, leaf.pageId(), right.get(0).key.clone(), rightPage.pageId());
    }

    private void insertSeparator(
            Edit edit, List<Integer> path, int parentLevel, int leftId, byte[] separator, int rightId) {
        if (parentLevel < 0) {
            Page root = allocate(edit, PageType.INTERNAL);
            InternalNode.write(root, List.of(
                    new InternalNode.Entry(null, leftId),
                    new InternalNode.Entry(separator, rightId)));
            edit.dirty.put(root.pageId(), root);
            edit.rootId = root.pageId();
            return;
        }
        Page parent = page(edit, path.get(parentLevel));
        List<InternalNode.Entry> entries = new ArrayList<>(InternalNode.read(parent));
        int index = InternalNode.childIndex(entries, leftId);
        entries.add(index + 1, new InternalNode.Entry(separator, rightId));
        if (InternalNode.fits(entries)) {
            InternalNode.write(parent, entries);
            edit.dirty.put(parent.pageId(), parent);
            return;
        }
        splitInternal(edit, path, parentLevel, parent, entries);
    }

    private void splitInternal(
            Edit edit, List<Integer> path, int parentLevel, Page parent, List<InternalNode.Entry> entries) {
        int cut = InternalNode.splitIndex(entries, false);
        if (cut < 0) {
            throw new IllegalStateException("internal page " + parent.pageId() + " has no fitting split");
        }
        List<InternalNode.Entry> left = new ArrayList<>(entries.subList(0, cut));
        byte[] promoted = entries.get(cut).separator.clone();
        List<InternalNode.Entry> right = InternalNode.rightOf(entries, cut);
        Page rightPage = allocate(edit, PageType.INTERNAL);
        InternalNode.write(parent, left);
        InternalNode.write(rightPage, right);
        edit.dirty.put(parent.pageId(), parent);
        edit.dirty.put(rightPage.pageId(), rightPage);
        insertSeparator(edit, path, parentLevel - 1, parent.pageId(), promoted, rightPage.pageId());
    }

    private void repair(Edit edit, List<Integer> path, int level) {
        if (edit.freed.contains(path.get(level))) {
            return;
        }
        Page node = page(edit, path.get(level));
        if (level == 0) {
            collapseRoot(edit, node);
            return;
        }
        if (!needsRepair(node)) {
            return;
        }
        int parentLevel = level - 1;
        Page parent = page(edit, path.get(parentLevel));
        List<InternalNode.Entry> entries = InternalNode.read(parent);
        int index = InternalNode.childIndex(entries, node.pageId());
        if (index + 1 < entries.size()) {
            Page right = page(edit, entries.get(index + 1).child);
            if (redistribute(edit, path, parentLevel, index, node, right, true)) {
                return;
            }
            if (merge(edit, path, parentLevel, index, node, right)) {
                return;
            }
            if (redistribute(edit, path, parentLevel, index, node, right, false)) {
                return;
            }
        }
        if (index > 0) {
            Page left = page(edit, InternalNode.read(page(edit, path.get(parentLevel))).get(index - 1).child);
            if (redistribute(edit, path, parentLevel, index - 1, left, node, true)) {
                return;
            }
            if (merge(edit, path, parentLevel, index - 1, left, node)) {
                return;
            }
            if (redistribute(edit, path, parentLevel, index - 1, left, node, false)) {
                return;
            }
        }
        throw new IllegalStateException("cannot rebalance page " + node.pageId());
    }

    private boolean needsRepair(Page node) {
        if (node.type() == PageType.LEAF) {
            List<LeafNode.Cell> cells = LeafNode.read(node);
            return cells.isEmpty() || LeafNode.used(cells) < NodeLayout.MIN_USED;
        }
        List<InternalNode.Entry> entries = InternalNode.read(node);
        return entries.size() < 2 || InternalNode.used(entries) < NodeLayout.MIN_USED;
    }

    private boolean redistribute(
            Edit edit,
            List<Integer> path,
            int parentLevel,
            int leftIndex,
            Page left,
            Page right,
            boolean requireHalf) {
        Page parent = page(edit, path.get(parentLevel));
        List<InternalNode.Entry> entries = new ArrayList<>(InternalNode.read(parent));
        if (left.type() == PageType.LEAF) {
            List<LeafNode.Cell> combined = new ArrayList<>(LeafNode.read(left));
            combined.addAll(LeafNode.read(right));
            int cut = LeafNode.splitIndex(combined, requireHalf);
            if (cut < 0) {
                return false;
            }
            List<LeafNode.Cell> leftCells = new ArrayList<>(combined.subList(0, cut));
            List<LeafNode.Cell> rightCells = new ArrayList<>(combined.subList(cut, combined.size()));
            int sibling = right.rightSibling();
            LeafNode.write(left, leftCells);
            LeafNode.write(right, rightCells);
            right.setRightSibling(sibling);
            left.setRightSibling(right.pageId());
            edit.dirty.put(left.pageId(), left);
            edit.dirty.put(right.pageId(), right);
            entries.set(leftIndex + 1, new InternalNode.Entry(rightCells.get(0).key.clone(), right.pageId()));
        } else {
            List<InternalNode.Entry> combined = combinedInternal(entries.get(leftIndex + 1).separator, left, right);
            int cut = InternalNode.splitIndex(combined, requireHalf);
            if (cut < 0) {
                return false;
            }
            List<InternalNode.Entry> leftEntries = new ArrayList<>(combined.subList(0, cut));
            byte[] promoted = combined.get(cut).separator.clone();
            List<InternalNode.Entry> rightEntries = InternalNode.rightOf(combined, cut);
            InternalNode.write(left, leftEntries);
            InternalNode.write(right, rightEntries);
            edit.dirty.put(left.pageId(), left);
            edit.dirty.put(right.pageId(), right);
            entries.set(leftIndex + 1, new InternalNode.Entry(promoted, right.pageId()));
        }
        if (!writeParent(edit, path, parentLevel, parent, entries)) {
            repair(edit, path, parentLevel);
        }
        return true;
    }

    private boolean merge(
            Edit edit, List<Integer> path, int parentLevel, int leftIndex, Page left, Page right) {
        Page parent = page(edit, path.get(parentLevel));
        List<InternalNode.Entry> entries = new ArrayList<>(InternalNode.read(parent));
        if (left.type() == PageType.LEAF) {
            List<LeafNode.Cell> combined = new ArrayList<>(LeafNode.read(left));
            combined.addAll(LeafNode.read(right));
            if (!LeafNode.fits(combined)) {
                return false;
            }
            int sibling = right.rightSibling();
            LeafNode.write(left, combined);
            left.setRightSibling(sibling);
            edit.dirty.put(left.pageId(), left);
        } else {
            List<InternalNode.Entry> combined = combinedInternal(entries.get(leftIndex + 1).separator, left, right);
            if (!InternalNode.fits(combined)) {
                return false;
            }
            InternalNode.write(left, combined);
            edit.dirty.put(left.pageId(), left);
        }
        entries.remove(leftIndex + 1);
        freePage(edit, right.pageId());
        if (!writeParent(edit, path, parentLevel, parent, entries)) {
            repair(edit, path, parentLevel);
        }
        return true;
    }

    private List<InternalNode.Entry> combinedInternal(byte[] separator, Page left, Page right) {
        List<InternalNode.Entry> combined = new ArrayList<>(InternalNode.read(left));
        List<InternalNode.Entry> rightEntries = InternalNode.read(right);
        combined.add(new InternalNode.Entry(separator.clone(), rightEntries.get(0).child));
        for (int i = 1; i < rightEntries.size(); i++) {
            combined.add(rightEntries.get(i));
        }
        return combined;
    }

    /**
     * @return {@code true} when the parent itself split
     */
    private boolean writeParent(
            Edit edit, List<Integer> path, int parentLevel, Page parent, List<InternalNode.Entry> entries) {
        if (InternalNode.fits(entries)) {
            InternalNode.write(parent, entries);
            edit.dirty.put(parent.pageId(), parent);
            return false;
        }
        splitInternal(edit, path, parentLevel, parent, entries);
        return true;
    }

    private void collapseRoot(Edit edit, Page root) {
        if (root.type() != PageType.INTERNAL) {
            return;
        }
        List<InternalNode.Entry> entries = InternalNode.read(root);
        if (entries.size() != 1) {
            return;
        }
        edit.rootId = entries.get(0).child;
        freePage(edit, root.pageId());
    }

    private void freePage(Edit edit, int pageId) {
        if (pageId == edit.rootId) {
            throw new IllegalStateException("refusing to free the root page " + pageId);
        }
        if (!edit.freed.contains(pageId)) {
            edit.freed.add(pageId);
        }
    }

    private List<Integer> pathTo(Edit edit, byte[] key) {
        List<Integer> path = new ArrayList<>();
        int pageId = edit.rootId;
        for (int depth = 0; depth < 64; depth++) {
            if (path.contains(pageId)) {
                throw new CorruptionException("cycle at page " + pageId);
            }
            path.add(pageId);
            Page page = page(edit, pageId);
            if (page.type() == PageType.LEAF) {
                return path;
            }
            if (page.type() != PageType.INTERNAL) {
                throw new CorruptionException("page " + pageId + " is not a tree page");
            }
            pageId = InternalNode.child(page, key);
        }
        throw new CorruptionException("tree taller than 64");
    }

    private int leftmostLeaf(Edit edit) {
        int pageId = edit.rootId;
        for (int depth = 0; depth < 64; depth++) {
            Page page = page(edit, pageId);
            if (page.type() == PageType.LEAF) {
                return pageId;
            }
            pageId = InternalNode.read(page).get(0).child;
        }
        throw new CorruptionException("tree taller than 64");
    }

    private Page page(Edit edit, int pageId) {
        Page dirty = edit.dirty.get(pageId);
        if (dirty != null) {
            return dirty;
        }
        Page frame = pool.pin(pageId);
        try {
            return frame.copy();
        } finally {
            pool.unpin(pageId);
        }
    }

    private void install(Edit edit) {
        for (int pageId : edit.freed) {
            edit.dirty.remove(pageId);
        }
        if (redoLog != null) {
            redoLog.commit(
                    edit.dirty,
                    List.copyOf(edit.allocated),
                    List.copyOf(edit.freed),
                    store.rootPageId(),
                    edit.rootId);
        }
        for (Page page : List.copyOf(edit.dirty.values())) {
            Page frame = pool.pin(page.pageId());
            try {
                frame.copyFrom(page);
                pool.markDirty(page.pageId());
            } finally {
                pool.unpin(page.pageId());
            }
        }
        if (edit.rootId != store.rootPageId()) {
            store.setRootPageId(edit.rootId);
        }
        for (int pageId : edit.freed) {
            pool.discard(pageId);
            store.free(pageId);
        }
    }

    private static byte[] copyKey(byte[] key) {
        Objects.requireNonNull(key, "key");
        if (key.length < 1 || key.length > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("key length must be 1 to " + MAX_KEY_LENGTH + " bytes");
        }
        return key.clone();
    }

    private static byte[] copyValue(byte[] value) {
        Objects.requireNonNull(value, "value");
        if (value.length > MAX_VALUE_LENGTH) {
            throw new IllegalArgumentException("value length must be 0 to " + MAX_VALUE_LENGTH + " bytes");
        }
        return value.clone();
    }

    private static byte[] copyBound(byte[] bound) {
        if (bound.length > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("scan bound length must be 0 to " + MAX_KEY_LENGTH + " bytes");
        }
        return bound.clone();
    }

    private static final class Edit {
        private final Map<Integer, Page> dirty = new LinkedHashMap<>();
        private final List<Integer> freed = new ArrayList<>();
        private final List<Integer> allocated = new ArrayList<>();
        private int rootId;

        private Edit(int rootId) {
            this.rootId = rootId;
        }
    }
}
