package io.nexusdb.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.engine.LocalEngine;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KvStateMachineTest {

    @TempDir
    Path directory;

    @TempDir
    Path otherDirectory;

    @Test
    void appliesPutDeleteAndCasInOrder() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {10}).encode());
            assertArrayEquals(new byte[] {10}, engine.get(new byte[] {1}).orElseThrow());
            machine.apply(2, ReplicatedCommand.cas("c", 2, new byte[] {1}, new byte[] {10}, new byte[] {20}).encode());
            assertArrayEquals(new byte[] {20}, engine.get(new byte[] {1}).orElseThrow());
            machine.apply(3, ReplicatedCommand.delete("c", 3, new byte[] {1}).encode());
            assertTrue(engine.get(new byte[] {1}).isEmpty());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 3).orElseThrow());
            assertEquals(3, machine.lastApplied());
        }
    }

    @Test
    void retriedPutDoesNotExecuteTwice() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {1}).encode());
            // Same client id retries the same mutation; it must not re-execute.
            machine.apply(2, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {9}).encode());
            assertArrayEquals(new byte[] {1}, engine.get(new byte[] {1}).orElseThrow());
            assertEquals(2, machine.lastApplied());
        }
    }

    @Test
    void retriedDeleteReturnsSavedResult() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            engine.put(new byte[] {1}, new byte[] {1});
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.delete("c", 1, new byte[] {1}).encode());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 1).orElseThrow());
            engine.put(new byte[] {1}, new byte[] {2});
            // Retry of the first delete must return the saved result, not re-delete.
            machine.apply(2, ReplicatedCommand.delete("c", 1, new byte[] {1}).encode());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 1).orElseThrow());
            assertArrayEquals(new byte[] {2}, engine.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void retriedCasReturnsSavedApplied() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.cas("c", 1, new byte[] {1}, null, new byte[] {5}).encode());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 1).orElseThrow());
            engine.put(new byte[] {1}, new byte[] {6});
            machine.apply(2, ReplicatedCommand.cas("c", 1, new byte[] {1}, null, new byte[] {5}).encode());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 1).orElseThrow());
            assertArrayEquals(new byte[] {6}, engine.get(new byte[] {1}).orElseThrow());
        }
    }

    @Test
    void skippedIndexIsIgnoredButGapThrows() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {1}).encode());
            machine.apply(1, ReplicatedCommand.put("c", 2, new byte[] {1}, new byte[] {9}).encode());
            assertArrayEquals(new byte[] {1}, engine.get(new byte[] {1}).orElseThrow());
            assertThrows(
                    IllegalStateException.class,
                    () -> machine.apply(3, ReplicatedCommand.put("c", 3, new byte[] {1}, new byte[] {3}).encode()));
        }
    }

    @Test
    void snapshotRestoresIntoFreshEngine() {
        byte[] snapshot;
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine);
            machine.apply(1, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {1}).encode());
            machine.apply(2, ReplicatedCommand.put("c", 2, new byte[] {2}, new byte[] {2}).encode());
            machine.apply(3, ReplicatedCommand.delete("c", 3, new byte[] {1}).encode());
            snapshot = machine.snapshot();
            assertEquals(3, machine.lastApplied());
        }
        try (LocalEngine engine = LocalEngine.create(otherDirectory)) {
            engine.put(new byte[] {7}, new byte[] {7});
            KvStateMachine machine = new KvStateMachine(engine);
            machine.restore(snapshot);
            assertEquals(3, machine.lastApplied());
            assertTrue(engine.get(new byte[] {7}).isEmpty());
            assertTrue(engine.get(new byte[] {1}).isEmpty());
            assertArrayEquals(new byte[] {2}, engine.get(new byte[] {2}).orElseThrow());
            assertArrayEquals(new byte[] {1}, machine.resultFor("c", 3).orElseThrow());
            // Next apply continues from the snapshot index.
            machine.apply(4, ReplicatedCommand.put("c", 4, new byte[] {3}, new byte[] {3}).encode());
            assertArrayEquals(new byte[] {3}, engine.get(new byte[] {3}).orElseThrow());
        }
    }

    @Test
    void windowEvictsEldestResults() {
        try (LocalEngine engine = LocalEngine.create(directory)) {
            KvStateMachine machine = new KvStateMachine(engine, 2);
            machine.apply(1, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {1}).encode());
            machine.apply(2, ReplicatedCommand.put("c", 2, new byte[] {1}, new byte[] {2}).encode());
            machine.apply(3, ReplicatedCommand.put("c", 3, new byte[] {1}, new byte[] {3}).encode());
            assertEquals(2, machine.dedupSize());
            // Request 1 was evicted, so its retry executes again.
            machine.apply(4, ReplicatedCommand.put("c", 1, new byte[] {1}, new byte[] {9}).encode());
            assertArrayEquals(new byte[] {9}, engine.get(new byte[] {1}).orElseThrow());
            // Request 3 is still remembered, so its retry does not execute.
            machine.apply(5, ReplicatedCommand.put("c", 3, new byte[] {1}, new byte[] {8}).encode());
            assertArrayEquals(new byte[] {9}, engine.get(new byte[] {1}).orElseThrow());
        }
    }
}
