package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * Durable term/vote behavior: a node that restarts with the same
 * {@link PersistentState} recovers its term and vote, and cannot vote
 * twice in one term even across a restart.
 */
class RaftNodeDurabilityTest {

    private static final int[] PEERS = {1, 2, 3};

    /** In-memory {@link PersistentState} fake; survives any number of "restarts". */
    private static final class FakeStore implements PersistentState {
        final AtomicReference<PersistentState.State> state =
                new AtomicReference<>(new PersistentState.State(0, null));
        final AtomicReference<PersistentState.StoredSnapshot> snapshot = new AtomicReference<>();

        @Override
        public State loadState() {
            return state.get();
        }

        @Override
        public void persistState(long term, Integer votedFor) {
            state.set(new State(term, votedFor));
        }

        @Override
        public StoredSnapshot loadSnapshot() {
            return snapshot.get();
        }

        @Override
        public void persistSnapshot(long lastIncludedIndex, long lastIncludedTerm, byte[] data) {
            snapshot.set(new StoredSnapshot(lastIncludedIndex, lastIncludedTerm, data));
        }
    }

    @Test
    void termAndVoteRecoverAndDoubleVoteIsImpossible() {
        FakeStore store = new FakeStore();
        RaftNode node = new RaftNode(
                1, PEERS, new InMemoryRaftLog(), new InMemoryMapStateMachine(),
                message -> {
                },
                null, null, store);

        assertTrue(node.handleRequestVote(new RaftMessage.RequestVote(2, 1, 5, 0, 0), 10).voteGranted());
        assertEquals(5, node.currentTerm());

        // Restart: a new node instance, same persistent state and no log.
        RaftNode restarted =
                new RaftNode(1, PEERS, new InMemoryRaftLog(), new InMemoryMapStateMachine(), message -> {
                }, null, null, store);
        assertEquals(5, restarted.currentTerm());
        assertEquals(2, restarted.votedFor());

        // The vote for peer 2 must not be re-granted to peer 3 in the same term.
        assertFalse(restarted.handleRequestVote(new RaftMessage.RequestVote(3, 1, 5, 0, 0), 20).voteGranted());
    }

    @Test
    void snapshotPositionRecoversAcrossRestart() {
        FakeStore store = new FakeStore();
        store.snapshot.set(new PersistentState.StoredSnapshot(9, 3, new byte[] {1, 2, 3}));
        RaftNode node = new RaftNode(
                1, PEERS, new InMemoryRaftLog(), new InMemoryMapStateMachine(),
                message -> {
                },
                null, null, store);
        // commitIndexTerm() reads the snapshot boundary; 0 only when none is recovered.
        assertEquals(3, node.commitIndexTerm());
        assertEquals(9, node.commitIndex());
        assertEquals(9, node.lastApplied());
    }

    @Test
    void noStoreKeepsDefaultState() {
        RaftNode node = new RaftNode(
                1, PEERS, new InMemoryRaftLog(), new InMemoryMapStateMachine(),
                message -> {
                },
                null, null);
        assertEquals(0, node.currentTerm());
        assertNull(node.votedFor());
    }
}
