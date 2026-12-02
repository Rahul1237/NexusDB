package io.nexusdb.raft;

/**
 * Durable term/vote/snapshot store for one {@link RaftNode}.
 *
 * <p>{@link RaftNode} persists through this interface <em>before</em> a vote
 * or append response leaves the node, and before RequestVote messages are
 * sent after an election timeout. The simulator and tests pass {@code null}
 * (volatile state) instead.
 */
public interface PersistentState {

    /** Recovered term and vote from the last persisted values. */
    record State(long term, Integer votedFor) {
    }

    /** Recovered snapshot metadata and bytes, or {@code null} when none exists. */
    record StoredSnapshot(long index, long term, byte[] data) {
    }

    State loadState();

    void persistState(long term, Integer votedFor);

    StoredSnapshot loadSnapshot();

    void persistSnapshot(long lastIncludedIndex, long lastIncludedTerm, byte[] data);
}
