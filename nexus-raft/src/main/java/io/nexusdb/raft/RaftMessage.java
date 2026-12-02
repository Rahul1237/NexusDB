package io.nexusdb.raft;

import java.util.List;

/** Messages exchanged by Raft peers. */
public sealed interface RaftMessage {

    int from();

    int to();

    record RequestVote(int from, int to, long term, long lastLogIndex, long lastLogTerm) implements RaftMessage {
    }

    record RequestVoteResponse(int from, int to, long term, boolean voteGranted) implements RaftMessage {
    }

    record AppendEntries(
            int from,
            int to,
            long term,
            long prevLogIndex,
            long prevLogTerm,
            List<LogEntry> entries,
            long leaderCommit)
            implements RaftMessage {
        public AppendEntries {
            entries = List.copyOf(entries);
        }
    }

    record AppendEntriesResponse(
            int from, int to, long term, boolean success, long matchIndex, long conflictIndex)
            implements RaftMessage {
    }

    record InstallSnapshot(
            int from,
            int to,
            long term,
            long lastIncludedIndex,
            long lastIncludedTerm,
            byte[] data)
            implements RaftMessage {
        public InstallSnapshot {
            data = data.clone();
        }
    }

    record InstallSnapshotResponse(int from, int to, long term) implements RaftMessage {
    }
}
