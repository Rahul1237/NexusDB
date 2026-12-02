package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FilePersistentStateTest {

    @Test
    void defaultsWhenNothingPersisted(@TempDir Path directory) {
        try (FilePersistentState store = new FilePersistentState(directory)) {
            assertEquals(new PersistentState.State(0, null), store.loadState());
            assertNull(store.loadSnapshot());
        }
    }

    @Test
    void roundTripsTermVoteAndSnapshot(@TempDir Path directory) {
        try (FilePersistentState store = new FilePersistentState(directory)) {
            store.persistState(7L, 3);
            store.persistSnapshot(10L, 6L, "snapshot-data".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        try (FilePersistentState store = new FilePersistentState(directory)) {
            assertEquals(new PersistentState.State(7L, 3), store.loadState());
            PersistentState.StoredSnapshot snapshot = store.loadSnapshot();
            assertEquals(10L, snapshot.index());
            assertEquals(6L, snapshot.term());
            assertArrayEquals("snapshot-data".getBytes(java.nio.charset.StandardCharsets.UTF_8), snapshot.data());
        }
    }

    @Test
    void persistNeverResetsRecoveredState(@TempDir Path directory) {
        try (FilePersistentState store = new FilePersistentState(directory)) {
            store.persistState(3L, null);
        }
        // Reopening must not zero the recovered values (write-on-open must be a no-op for existing files).
        try (FilePersistentState store = new FilePersistentState(directory)) {
            assertEquals(new PersistentState.State(3L, null), store.loadState());
        }
    }
}
