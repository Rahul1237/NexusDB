package io.nexusdb.storage.btree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.nexusdb.storage.buffer.BufferPool;
import io.nexusdb.storage.page.PageStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class BplusTreeProperties {

    @Property(tries = 25)
    void matchesATreeMap(@ForAll("programs") Program program) throws IOException {
        Path directory = Files.createTempDirectory("nexus-tree");
        try (PageStore store = PageStore.create(directory)) {
            try (BufferPool pool = new BufferPool(store, 16, page -> { })) {
                BplusTree tree = BplusTree.open(store, pool);
                TreeMap<byte[], byte[]> map = new TreeMap<>(UnsignedBytes::compare);
                for (Op op : program.ops()) {
                    byte[] key = program.keys().get(Math.floorMod(op.keyIndex(), program.keys().size()));
                    if (op.kind() == Kind.PUT) {
                        byte[] value = program.values().get(Math.floorMod(op.valueIndex(), program.values().size()));
                        tree.put(key, value);
                        map.put(key.clone(), value.clone());
                    } else {
                        assertEquals(map.remove(key) != null, tree.delete(key));
                    }
                    assertSame(tree, map, program.keys());
                }
                tree.checkInvariants();
                if (program.keys().size() >= 2) {
                    byte[] left = program.keys().get(0);
                    byte[] right = program.keys().get(1);
                    if (UnsignedBytes.compare(left, right) == 0) {
                        return;
                    }
                    if (UnsignedBytes.compare(left, right) > 0) {
                        byte[] swap = left;
                        left = right;
                        right = swap;
                    }
                    assertSameRange(tree, map, left, right);
                }
            }
        } finally {
            delete(directory);
        }
    }

    @Provide
    Arbitrary<Program> programs() {
        Arbitrary<List<byte[]>> keys = Arbitraries.bytes()
                .array(byte[].class)
                .ofMinSize(1)
                .ofMaxSize(32)
                .list()
                .ofMinSize(4)
                .ofMaxSize(24);
        Arbitrary<List<byte[]>> values = Arbitraries.bytes()
                .array(byte[].class)
                .ofMaxSize(400)
                .list()
                .ofMinSize(1)
                .ofMaxSize(24);
        Arbitrary<List<Op>> ops = Combinators.combine(
                        Arbitraries.of(Kind.values()),
                        Arbitraries.integers().between(0, 23),
                        Arbitraries.integers().between(0, 23))
                .as(Op::new)
                .list()
                .ofMinSize(1)
                .ofMaxSize(60);
        return Combinators.combine(keys, values, ops).as(Program::new);
    }

    private static void assertSame(BplusTree tree, TreeMap<byte[], byte[]> map, List<byte[]> keys) {
        List<BplusTree.Entry> scan = tree.scan(null, null, Integer.MAX_VALUE);
        assertEquals(map.size(), scan.size());
        int index = 0;
        for (var entry : map.entrySet()) {
            assertArrayEquals(entry.getKey(), scan.get(index).key());
            assertArrayEquals(entry.getValue(), scan.get(index).value());
            index++;
        }
        for (byte[] key : keys) {
            byte[] expected = map.get(key);
            if (expected == null) {
                assertEquals(java.util.Optional.empty(), tree.get(key));
            } else {
                assertArrayEquals(expected, tree.get(key).orElseThrow());
            }
        }
    }

    private static void assertSameRange(
            BplusTree tree, TreeMap<byte[], byte[]> map, byte[] start, byte[] end) {
        List<BplusTree.Entry> scan = tree.scan(start, end, Integer.MAX_VALUE);
        List<byte[]> expected = new java.util.ArrayList<>();
        for (byte[] key : map.subMap(start, true, end, false).keySet()) {
            expected.add(key);
        }
        assertEquals(expected.size(), scan.size());
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), scan.get(i).key());
        }
    }

    private static void delete(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }
    }

    private enum Kind {
        PUT,
        DELETE
    }

    private record Op(Kind kind, int keyIndex, int valueIndex) {
    }

    private record Program(List<byte[]> keys, List<byte[]> values, List<Op> ops) {
    }
}
