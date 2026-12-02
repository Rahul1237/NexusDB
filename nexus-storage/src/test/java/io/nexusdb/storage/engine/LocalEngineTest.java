package io.nexusdb.storage.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import io.nexusdb.storage.wal.SimulatedCrashException;
import io.nexusdb.storage.wal.Wal;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalEngineTest {

    @TempDir
    Path directory;

    @Test
    void putIsAbsentOnDiskUntilRecoveryReplaysTheLog() {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(new byte[] {1}, new byte[] {2});
        engine.crashForTest();

        DiskRoot root = diskRoot(directory);
        assertEquals(PageType.LEAF, root.type());
        assertEquals(0, root.cells());

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(new byte[] {2}, recovered.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void crashDuringTheSplitLeavesTheLastCommittedLeaf() {
        LocalEngine engine = LocalEngine.create(directory);
        try {
            engine.put(maxKey(1), maxValue(1));
            engine.put(maxKey(2), maxValue(2));
            engine.put(maxKey(3), maxValue(3));
            engine.crashOnNextForceForTest();
            assertThrows(SimulatedCrashException.class, () -> engine.put(maxKey(4), maxValue(4)));
            engine.crashForTest();
        } finally {
            engine.close();
        }

        assertEquals(PageType.LEAF, diskRoot(directory).type());
        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(maxValue(1), recovered.get(maxKey(1)).orElseThrow());
            assertArrayEquals(maxValue(2), recovered.get(maxKey(2)).orElseThrow());
            assertArrayEquals(maxValue(3), recovered.get(maxKey(3)).orElseThrow());
            assertTrue(recovered.get(maxKey(4)).isEmpty());
        }
        assertEquals(PageType.LEAF, diskRoot(directory).type());
    }

    @Test
    void committedSplitIsRedoneWhenTheNewRootWasNeverFlushed() {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(maxKey(1), maxValue(1));
        engine.put(maxKey(2), maxValue(2));
        engine.put(maxKey(3), maxValue(3));
        engine.put(maxKey(4), maxValue(4));
        engine.crashForTest();

        DiskRoot root = diskRoot(directory);
        assertEquals(PageType.INTERNAL, root.type());
        assertEquals(0, root.cells());

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(maxValue(1), recovered.get(maxKey(1)).orElseThrow());
            assertArrayEquals(maxValue(4), recovered.get(maxKey(4)).orElseThrow());
            assertEquals(4, recovered.scan(null, null, 10).size());
        }
    }

    @Test
    void tornTailDropsTheUncommittedSuffix() throws IOException {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(new byte[] {1}, new byte[] {1});
        engine.put(new byte[] {2}, new byte[] {2});
        engine.crashForTest();

        Path log = directory.resolve(Wal.FILE_NAME);
        try (FileChannel channel = FileChannel.open(log, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(new byte[] {1}, recovered.get(new byte[] {1}).orElseThrow());
            assertTrue(recovered.get(new byte[] {2}).isEmpty());
        }
    }

    @Test
    void checksumMismatchBeforeALaterRecordRefusesStartup() throws IOException {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(new byte[] {1}, new byte[] {1});
        engine.put(new byte[] {2}, new byte[] {2});
        engine.crashForTest();

        Path log = directory.resolve(Wal.FILE_NAME);
        byte[] bytes = Files.readAllBytes(log);
        bytes[22] ^= 0x01;
        Files.write(log, bytes);

        assertThrows(CorruptionException.class, () -> LocalEngine.open(directory));
    }

    @Test
    void emptyValueSurvivesAndIsDistinctFromMissing() {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(new byte[] {1}, new byte[0]);
        engine.crashForTest();

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(new byte[0], recovered.get(new byte[] {1}).orElseThrow());
            assertTrue(recovered.get(new byte[] {2}).isEmpty());
        }
    }

    @Test
    void reopeningAfterAFlushDoesNotDuplicateTheCell() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            engine.put(new byte[] {1}, new byte[] {2});
        }
        try (LocalEngine again = LocalEngine.open(directory)) {
            assertEquals(1, again.scan(null, null, 10).size());
            assertArrayEquals(new byte[] {2}, again.get(new byte[] {1}).orElseThrow());
        }
        try (LocalEngine third = LocalEngine.open(directory)) {
            assertEquals(1, third.scan(null, null, 10).size());
        }
    }

    @Test
    void groupedPutDisappearsWhenForceIsSkipped() {
        LocalEngine engine = LocalEngine.create(directory, LocalEngine.Sync.GROUPED);
        engine.put(new byte[] {1}, new byte[] {9});
        engine.crashForTest();

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertTrue(recovered.get(new byte[] {1}).isEmpty());
        }
    }

    @Test
    void groupedPutStaysAfterAnExplicitForce() {
        LocalEngine engine = LocalEngine.create(directory, LocalEngine.Sync.GROUPED);
        engine.put(new byte[] {1}, new byte[] {9});
        engine.force();
        engine.crashForTest();

        assertEquals(0, diskRoot(directory).cells());
        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(new byte[] {9}, recovered.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void checkpointThenAnotherPutRecoversBoth() {
        LocalEngine engine = LocalEngine.create(directory);
        engine.put(new byte[] {1}, new byte[] {1});
        engine.checkpoint();
        assertTrue(engine.checkpointLsn() > 0);
        engine.put(new byte[] {2}, new byte[] {2});
        engine.crashForTest();

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertArrayEquals(new byte[] {1}, recovered.get(new byte[] {1}).orElseThrow());
            assertArrayEquals(new byte[] {2}, recovered.get(new byte[] {2}).orElseThrow());
        }
    }

    @Test
    void compareAndSetUpdatesOnlyTheObservedValue() {
        LocalEngine engine = LocalEngine.create(directory);
        try {
            assertTrue(engine.compareAndSet(new byte[] {1}, null, new byte[] {1}));
            assertFalse(engine.compareAndSet(new byte[] {1}, null, new byte[] {9}));
            assertArrayEquals(new byte[] {1}, engine.get(new byte[] {1}).orElseThrow());
            assertTrue(engine.compareAndSet(new byte[] {1}, new byte[] {1}, new byte[] {2}));
            assertFalse(engine.compareAndSet(new byte[] {1}, new byte[] {1}, new byte[] {3}));
            assertArrayEquals(new byte[] {2}, engine.get(new byte[] {1}).orElseThrow());
            engine.put(new byte[] {4}, new byte[0]);
            assertTrue(engine.compareAndSet(new byte[] {4}, new byte[0], new byte[] {5}));
            assertTrue(engine.compareAndSet(new byte[] {1}, new byte[] {2}, null));
            assertTrue(engine.get(new byte[] {1}).isEmpty());
            engine.crashForTest();
        } finally {
            engine.close();
        }

        try (LocalEngine recovered = LocalEngine.open(directory)) {
            assertTrue(recovered.get(new byte[] {1}).isEmpty());
            assertArrayEquals(new byte[] {5}, recovered.get(new byte[] {4}).orElseThrow());
        }
    }

    private static byte[] maxKey(int marker) {
        byte[] key = new byte[BplusTree.MAX_KEY_LENGTH];
        key[0] = (byte) marker;
        return key;
    }

    private static byte[] maxValue(int marker) {
        byte[] value = new byte[BplusTree.MAX_VALUE_LENGTH];
        value[0] = (byte) marker;
        return value;
    }

    private static DiskRoot diskRoot(Path directory) {
        try (PageStore store = PageStore.open(directory)) {
            var root = store.read(store.rootPageId());
            return new DiskRoot(root.type(), root.cellCount());
        }
    }

    private record DiskRoot(PageType type, int cells) {
    }
}
