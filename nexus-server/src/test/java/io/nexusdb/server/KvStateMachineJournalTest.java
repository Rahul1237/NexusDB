package io.nexusdb.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.engine.LocalEngine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KvStateMachineJournalTest {

    private static byte[] putCommand(String clientId, long requestId, String key, String value) {
        return ReplicatedCommand
                .put(clientId, requestId, key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8))
                .encode();
    }

    @Test
    void dedupWindowAndCursorSurviveReopen(@TempDir Path directory) throws Exception {
        Path journalFile = directory.resolve("kv-dedup.log");
        Path engineDir = directory.resolve("engine");
        try (LocalEngine engine = LocalEngine.create(engineDir)) {
            KvStateMachine machine = new KvStateMachine(engine, 1024, journalFile);
            machine.apply(1, putCommand("c1", 1, "k", "v1"));
            machine.apply(2, new byte[0]); // no-op marker
            machine.apply(3, putCommand("c1", 2, "k", "v2"));
            assertEquals(3, machine.lastApplied());
        }

        try (LocalEngine engine = LocalEngine.open(engineDir)) {
            KvStateMachine reopened = new KvStateMachine(engine, 1024, journalFile);
            assertEquals(3, reopened.lastApplied());
            assertEquals(2, reopened.dedupSize());
            assertTrue(reopened.resultFor("c1", 1).isPresent());

            // Re-applying old indexes is a no-op (returns without touching the engine).
            reopened.apply(1, putCommand("c1", 1, "k", "CHANGED"));
            assertEquals(3, reopened.lastApplied());
            assertArrayEquals("v2".getBytes(StandardCharsets.UTF_8), engine.get("k".getBytes(StandardCharsets.UTF_8)).orElseThrow());
        }
    }

    @Test
    void journalRewriteOnRestoreMovesTheCursor(@TempDir Path directory) throws Exception {
        Path journalFile = directory.resolve("kv-dedup.log");
        Path engineDir = directory.resolve("engine");
        try (LocalEngine engine = LocalEngine.create(engineDir)) {
            KvStateMachine machine = new KvStateMachine(engine, 1024, journalFile);
            machine.apply(1, putCommand("c1", 1, "a", "1"));
            byte[] snapshot = machine.snapshot(); // lastApplied=1, window size 1
            machine.apply(2, putCommand("c1", 2, "b", "2"));
            machine.restore(snapshot);
            assertEquals(1, machine.lastApplied());
            assertEquals(1, machine.dedupSize());
        }
        try (LocalEngine engine = LocalEngine.open(engineDir)) {
            KvStateMachine reopened = new KvStateMachine(engine, 1024, journalFile);
            assertEquals(1, reopened.lastApplied());
            assertEquals(1, reopened.dedupSize());
            assertArrayEquals("1".getBytes(StandardCharsets.UTF_8), engine.get("a".getBytes(StandardCharsets.UTF_8)).orElseThrow());
            assertTrue(engine.get("b".getBytes(StandardCharsets.UTF_8)).isEmpty());
        }
    }
}
