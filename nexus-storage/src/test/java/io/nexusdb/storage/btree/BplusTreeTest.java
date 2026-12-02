package io.nexusdb.storage.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageLayout;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BplusTreeTest {

    @TempDir
    Path directory;

    @Test
    void twoMaximumCellsFitInOneLeaf() {
        int one = NodeLayout.leafCellBytes(BplusTree.MAX_KEY_LENGTH, BplusTree.MAX_VALUE_LENGTH);
        assertTrue(2 * one <= PageLayout.bodySize());
        assertTrue(4 * one > PageLayout.bodySize());
    }

    @Test
    void unsignedOrderAndReplaceAndScanBounds() {
        try (Harness harness = Harness.open(directory)) {
            harness.tree.put(new byte[] {(byte) 0xFF}, new byte[] {1});
            harness.tree.put(new byte[] {(byte) 0x7F}, new byte[] {2});
            harness.tree.put(new byte[] {0x01}, new byte[] {3});
            harness.tree.put(new byte[] {0x01, 0x00}, new byte[] {4});
            harness.tree.put(new byte[] {(byte) 0x7F}, new byte[] {9});

            assertArrayEquals(new byte[] {9}, harness.tree.get(new byte[] {(byte) 0x7F}).orElseThrow());
            assertEquals(Optional.empty(), harness.tree.get(new byte[] {(byte) 0x80}));
            List<BplusTree.Entry> scan = harness.tree.scan(null, null, 10);
            assertEquals(4, scan.size());
            assertArrayEquals(new byte[] {0x01}, scan.get(0).key());
            assertArrayEquals(new byte[] {0x01, 0x00}, scan.get(1).key());
            assertArrayEquals(new byte[] {(byte) 0x7F}, scan.get(2).key());
            assertArrayEquals(new byte[] {(byte) 0xFF}, scan.get(3).key());

            List<BplusTree.Entry> window = harness.tree.scan(new byte[] {(byte) 0x7F}, new byte[] {(byte) 0xFF}, 10);
            assertEquals(1, window.size());
            assertArrayEquals(new byte[] {(byte) 0x7F}, window.get(0).key());
            assertEquals(1, harness.tree.scan(null, null, 1).size());
            assertTrue(harness.tree.scan(new byte[] {0x02}, new byte[] {0x02}, 5).isEmpty());
            harness.tree.checkInvariants();
        }
    }

    @Test
    void emptyValueIsPresentAndMissingDeleteIsFalse() {
        try (Harness harness = Harness.open(directory)) {
            harness.tree.put(new byte[] {1}, new byte[0]);
            assertArrayEquals(new byte[0], harness.tree.get(new byte[] {1}).orElseThrow());
            assertFalse(harness.tree.delete(new byte[] {2}));
            assertTrue(harness.tree.delete(new byte[] {1}));
            assertEquals(Optional.empty(), harness.tree.get(new byte[] {1}));
            assertEquals(PageType.LEAF, harness.tree.rootType());
            harness.tree.checkInvariants();
        }
    }

    @Test
    void rejectsEmptyOversizedAndBadLimits() {
        try (Harness harness = Harness.open(directory)) {
            assertThrows(IllegalArgumentException.class, () -> harness.tree.put(new byte[0], new byte[] {1}));
            assertThrows(IllegalArgumentException.class, () -> harness.tree.put(new byte[257], new byte[] {1}));
            assertThrows(IllegalArgumentException.class, () -> harness.tree.put(new byte[] {1}, new byte[1025]));
            assertThrows(NullPointerException.class, () -> harness.tree.put(null, new byte[] {1}));
            assertThrows(IllegalArgumentException.class, () -> harness.tree.scan(null, null, -1));
        }
    }

    @Test
    void splitRootKeepsEveryKey() {
        try (Harness harness = Harness.open(directory)) {
            byte[] value = new byte[BplusTree.MAX_VALUE_LENGTH];
            List<byte[]> keys = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                byte[] key = new byte[BplusTree.MAX_KEY_LENGTH];
                key[0] = (byte) i;
                key[255] = (byte) (0xF0 + i);
                keys.add(key);
                value[0] = (byte) i;
                harness.tree.put(key, value.clone());
            }
            assertEquals(PageType.INTERNAL, harness.tree.rootType());
            for (int i = 0; i < keys.size(); i++) {
                assertEquals(i, harness.tree.get(keys.get(i)).orElseThrow()[0]);
            }
            harness.tree.checkInvariants();
        }
    }

    @Test
    void deleteMergesBackToAnEmptyLeaf() {
        try (Harness harness = Harness.open(directory)) {
            byte[] value = new byte[200];
            int count = 0;
            while (harness.tree.rootType() != PageType.INTERNAL) {
                count++;
                if (count > 80) {
                    throw new AssertionError("root did not split");
                }
                harness.tree.put(new byte[] {(byte) (count >>> 8), (byte) count}, value);
            }
            harness.tree.checkInvariants();
            for (int i = 1; i <= count; i++) {
                assertTrue(harness.tree.delete(new byte[] {(byte) (i >>> 8), (byte) i}));
            }
            assertEquals(PageType.LEAF, harness.tree.rootType());
            assertTrue(harness.tree.scan(null, null, 10).isEmpty());
            harness.tree.checkInvariants();
            harness.tree.put(new byte[] {1}, new byte[] {2});
            assertArrayEquals(new byte[] {2}, harness.tree.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void cleanReopenReturnsTheSameCells() {
        byte[] high = new byte[] {(byte) 0xFF, 0x01};
        try (PageStore store = PageStore.create(directory)) {
            try (BufferPool pool = new BufferPool(store, 16, page -> { })) {
                BplusTree tree = BplusTree.open(store, pool);
                tree.put(high, new byte[] {4, 5});
                tree.put(new byte[] {0x01}, new byte[] {1});
                for (int i = 0; i < 20; i++) {
                    tree.put(new byte[] {(byte) i, 0x20}, new byte[] {(byte) i});
                }
                tree.checkInvariants();
            }
        }
        try (PageStore store = PageStore.open(directory);
                BufferPool pool = new BufferPool(store, 16, page -> { })) {
            BplusTree tree = BplusTree.open(store, pool);
            assertArrayEquals(new byte[] {4, 5}, tree.get(high).orElseThrow());
            assertArrayEquals(new byte[] {1}, tree.get(new byte[] {0x01}).orElseThrow());
            assertEquals(22, tree.scan(null, null, 100).size());
            tree.checkInvariants();
        }
    }

    @Test
    void compareAndSetWithoutALog() {
        try (Harness harness = Harness.open(directory)) {
            assertTrue(harness.tree.compareAndSet(new byte[] {1}, null, new byte[] {1}));
            assertFalse(harness.tree.compareAndSet(new byte[] {1}, null, new byte[] {9}));
            assertTrue(harness.tree.compareAndSet(new byte[] {1}, new byte[] {1}, null));
            assertTrue(harness.tree.get(new byte[] {1}).isEmpty());
            assertTrue(harness.tree.compareAndSet(new byte[] {1}, null, new byte[0]));
            assertArrayEquals(new byte[0], harness.tree.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void leafCodecRoundTripKeepsUnsignedOrder() {
        Page page = Page.initialize(2, PageType.LEAF);
        List<LeafNode.Cell> cells = List.of(
                new LeafNode.Cell(new byte[] {0x01}, new byte[0]),
                new LeafNode.Cell(new byte[] {(byte) 0xFF}, new byte[] {9, 8}));
        LeafNode.write(page, cells);
        List<LeafNode.Cell> read = LeafNode.read(page);
        assertEquals(2, read.size());
        assertArrayEquals(new byte[] {0x01}, read.get(0).key);
        assertArrayEquals(new byte[0], read.get(0).value);
        assertArrayEquals(new byte[] {(byte) 0xFF}, read.get(1).key);
        assertArrayEquals(new byte[] {9, 8}, read.get(1).value);
    }

    private static final class Harness implements AutoCloseable {
        private final PageStore store;
        private final BufferPool pool;
        private final BplusTree tree;

        private Harness(PageStore store, BufferPool pool, BplusTree tree) {
            this.store = store;
            this.pool = pool;
            this.tree = tree;
        }

        private static Harness open(Path directory) {
            PageStore store = PageStore.create(directory);
            BufferPool pool = new BufferPool(store, 16, page -> { });
            return new Harness(store, pool, BplusTree.open(store, pool));
        }

        @Override
        public void close() {
            pool.close();
            store.close();
        }
    }
}
