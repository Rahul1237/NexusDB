package io.nexusdb.raft;

import io.nexusdb.common.metrics.MetricsRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * One Raft peer. Time is injected through {@link #tick(long)}. {@code currentTerm} and
 * {@code votedFor} are treated as durable before a vote or append response leaves this node.
 * All public methods are synchronized. The transport must not call back into this node
 * synchronously from inside {@link RaftTransport#send(RaftMessage)}.
 */
public final class RaftNode {

    public enum Role {
        FOLLOWER,
        CANDIDATE,
        LEADER
    }

    public static final long HEARTBEAT_MS = 50;
    public static final long ELECTION_MIN_MS = 150;
    public static final long ELECTION_MAX_MS = 300;

    private final int id;
    private final int[] peers;
    private final RaftLog log;
    private final StateMachine machine;
    private final RaftTransport transport;
    private final Long electionSeed;
    /** May be null; metrics are then skipped (the simulator passes null). */
    private final MetricsRegistry metrics;
    /** Optional durable store for term/vote/snapshot; null = volatile (simulator). */
    private final PersistentState store;

    private long currentTerm;
    private Integer votedFor;
    private Role role = Role.FOLLOWER;
    private long commitIndex;
    private long lastApplied;
    private long[] nextIndex = new long[0];
    private long[] matchIndex = new long[0];
    private long electionDeadline;
    private long heartbeatDeadline;
    private int votes;
    private Integer leaderId;
    private long snapshotIndex;
    private long snapshotTerm;
    private byte[] snapshotBytes = new byte[0];
    /** Pending ReadIndex confirmations; guarded by the node lock. */
    private final List<PendingConfirmation> pendingConfirmations = new ArrayList<>();
    /** Newest nowMs seen via tick/receive/RPC entry; the confirmation clock. */
    private long lastSeenMs;
    /** Last AppendEntries response term and arrival time per peer slot (reset on election). */
    private long[] lastAckTerm = new long[0];
    private long[] lastAckMs = new long[0];
    /**
     * Leader writes appended since the last log force (group commit). Safe to
     * defer: Raft needs entries on a majority, and a follower forces before
     * it acknowledges, so commit never depends on this node's own copy.
     */
    private int unflushedEntries;

    /** Maximum batched entries before an eager force (below the heartbeat cadence). */
    static final int MAX_BATCH_ENTRIES = 64;

    /** One in-flight ReadIndex confirmation. */
    private static final class PendingConfirmation {
        final long targetCommitIndex;
        final long startMs;
        final long deadlineMs;
        final CompletableFuture<Boolean> future = new CompletableFuture<>();

        PendingConfirmation(long targetCommitIndex, long startMs, long deadlineMs) {
            this.targetCommitIndex = targetCommitIndex;
            this.startMs = startMs;
            this.deadlineMs = deadlineMs;
        }
    }

    public RaftNode(int id, int[] peers, RaftLog log, StateMachine machine, RaftTransport transport) {
        this(id, peers, log, machine, transport, null, null);
    }

    public RaftNode(
            int id, int[] peers, RaftLog log, StateMachine machine, RaftTransport transport, Long electionSeed) {
        this(id, peers, log, machine, transport, electionSeed, null, null);
    }

    public RaftNode(
            int id,
            int[] peers,
            RaftLog log,
            StateMachine machine,
            RaftTransport transport,
            Long electionSeed,
            MetricsRegistry metrics) {
        this(id, peers, log, machine, transport, electionSeed, metrics, null);
    }

    public RaftNode(
            int id,
            int[] peers,
            RaftLog log,
            StateMachine machine,
            RaftTransport transport,
            Long electionSeed,
            MetricsRegistry metrics,
            PersistentState store) {
        this.id = id;
        this.peers = peers.clone();
        this.log = Objects.requireNonNull(log, "log");
        this.machine = Objects.requireNonNull(machine, "machine");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.electionSeed = electionSeed;
        this.metrics = metrics;
        this.store = store;
        if (store != null) {
            PersistentState.State state = store.loadState();
            this.currentTerm = state.term();
            this.votedFor = state.votedFor();
            PersistentState.StoredSnapshot snapshot = store.loadSnapshot();
            if (snapshot != null) {
                this.snapshotIndex = snapshot.index();
                this.snapshotTerm = snapshot.term();
                this.snapshotBytes = snapshot.data();
                this.commitIndex = Math.max(this.commitIndex, snapshotIndex);
                this.lastApplied = Math.max(this.lastApplied, snapshotIndex);
            }
        }
        resetElectionDeadline(0);
    }

    public int id() {
        return id;
    }

    public synchronized Role role() {
        return role;
    }

    public synchronized long currentTerm() {
        return currentTerm;
    }

    public synchronized Integer votedFor() {
        return votedFor;
    }

    public synchronized long commitIndex() {
        return commitIndex;
    }

    /**
     * Term of the entry at the commit index, or 0 when no entry is committed
     * yet. Leader reads are safe only when this equals {@link #currentTerm()}.
     */
    public synchronized long commitIndexTerm() {
        if (commitIndex == 0 || commitIndex < snapshotIndex) {
            return 0;
        }
        return termAt(commitIndex);
    }

    public synchronized long lastApplied() {
        return lastApplied;
    }

    public synchronized Integer leaderId() {
        return leaderId;
    }

    public RaftLog log() {
        return log;
    }

    public StateMachine machine() {
        return machine;
    }

    public synchronized void tick(long nowMs) {
        lastSeenMs = nowMs;
        if (unflushedEntries > 0) {
            flushLog();
        }
        applyCommitted();
        if (role == Role.LEADER) {
            if (nowMs >= heartbeatDeadline) {
                replicateAll();
                heartbeatDeadline = nowMs + HEARTBEAT_MS;
            }
        } else if (nowMs >= electionDeadline) {
            startElection(nowMs);
        }
        checkConfirmations(nowMs);
    }

    public synchronized boolean propose(byte[] command) {
        if (role != Role.LEADER) {
            return false;
        }
        log.appendBatched(List.of(new LogEntry(currentTerm, command)));
        unflushedEntries++;
        if (metrics != null) {
            metrics.set("raft_log_unflushed_entries", unflushedEntries);
        }
        if (unflushedEntries >= MAX_BATCH_ENTRIES) {
            flushLog();
        }
        replicateAll();
        return true;
    }

    /** Forces the durable log; called on the batch cap, each tick, and shutdown-adjacent paths. */
    private void flushLog() {
        log.flush();
        unflushedEntries = 0;
        if (metrics != null) {
            metrics.inc("raft_log_flushes_total");
            metrics.set("raft_log_unflushed_entries", 0);
        }
    }

    /**
     * ReadIndex confirmation for linearizable reads: completed with {@code true}
     * when the leader still holds its term — a majority, this node included,
     * acknowledged the leader's current term after the confirmation was
     * registered — and the state machine has applied the commit index captured
     * at call time. Completed with {@code false} when the node steps down or
     * {@code timeoutMs} passes on the time fed to {@link #tick(long)} and the
     * RPC entry points. Fresh round-trips are required: acknowledgments
     * received before registration (e.g. from behind a partition) do not count.
     *
     * <p>Confirmation also waits for a commit from the leader's own term
     * ({@link #commitIndexTerm()}): without it a fresh leader could serve a
     * read that misses entries committed by its predecessor.
     *
     * <p>Never blocks for the node lock; the caller waits on the future. Non-leaders
     * complete immediately with {@code false}.
     */
    public synchronized CompletableFuture<Boolean> confirmLeadership(long timeoutMs) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive, got " + timeoutMs);
        }
        if (role != Role.LEADER) {
            return CompletableFuture.completedFuture(false);
        }
        PendingConfirmation pending = new PendingConfirmation(commitIndex, lastSeenMs, lastSeenMs + timeoutMs);
        pendingConfirmations.add(pending);
        replicateAll();
        checkConfirmations(lastSeenMs);
        return pending.future;
    }

    public synchronized void receive(RaftMessage message, long nowMs) {
        lastSeenMs = nowMs;
        switch (message) {
            case RaftMessage.RequestVote vote -> transport.send(handleRequestVote(vote, nowMs));
            case RaftMessage.RequestVoteResponse response -> onRequestVoteResponse(response, nowMs);
            case RaftMessage.AppendEntries append -> transport.send(handleAppendEntries(append, nowMs));
            case RaftMessage.AppendEntriesResponse response -> onAppendEntriesResponse(response, nowMs);
            case RaftMessage.InstallSnapshot snapshot -> transport.send(handleInstallSnapshot(snapshot, nowMs));
            case RaftMessage.InstallSnapshotResponse ignored -> {
            }
        }
        applyCommitted();
    }

    /**
     * RPC entry points. These return the response directly, so a gRPC server can carry it as the
     * RPC result instead of sending it through the transport again.
     */
    public synchronized RaftMessage.RequestVoteResponse handleRequestVote(RaftMessage.RequestVote vote, long nowMs) {
        lastSeenMs = nowMs;
        RaftMessage.RequestVoteResponse response = onRequestVote(vote, nowMs);
        applyCommitted();
        return response;
    }

    public synchronized RaftMessage.AppendEntriesResponse handleAppendEntries(RaftMessage.AppendEntries append, long nowMs) {
        lastSeenMs = nowMs;
        RaftMessage.AppendEntriesResponse response = onAppendEntries(append, nowMs);
        applyCommitted();
        return response;
    }

    public synchronized RaftMessage.InstallSnapshotResponse handleInstallSnapshot(RaftMessage.InstallSnapshot snapshot, long nowMs) {
        lastSeenMs = nowMs;
        RaftMessage.InstallSnapshotResponse response = onInstallSnapshot(snapshot, nowMs);
        applyCommitted();
        return response;
    }

    public void forceElectionTimeout() {
        electionDeadline = 0;
    }

    /**
     * Compacts the local log through {@code lastIncludedIndex}. Used by tests that drive snapshots.
     */
    public synchronized void compact(long lastIncludedIndex) {
        if (lastIncludedIndex < 1 || lastIncludedIndex > log.lastIndex()) {
            throw new IllegalArgumentException("cannot compact through " + lastIncludedIndex);
        }
        snapshotTerm = log.termAt(lastIncludedIndex);
        snapshotIndex = lastIncludedIndex;
        snapshotBytes = machine.snapshot();
        log.compactThrough(lastIncludedIndex);
        if (store != null) {
            store.persistSnapshot(snapshotIndex, snapshotTerm, snapshotBytes);
        }
    }

    private void startElection(long nowMs) {
        becomeCandidate(nowMs);
        if (metrics != null) {
            metrics.inc("raft_elections_total");
        }
        long lastIndex = effectiveLastIndex();
        long lastTerm = effectiveLastTerm();
        for (int peer : peers) {
            if (peer == id) {
                continue;
            }
            transport.send(new RaftMessage.RequestVote(id, peer, currentTerm, lastIndex, lastTerm));
        }
        // A bare self-vote is a majority when there are no other peers.
        if (votes >= majority()) {
            becomeLeader(nowMs);
        }
    }

    private RaftMessage.RequestVoteResponse onRequestVote(RaftMessage.RequestVote vote, long nowMs) {
        if (vote.term() > currentTerm) {
            becomeFollower(vote.term(), nowMs);
        }
        boolean grant = false;
        if (vote.term() == currentTerm && (votedFor == null || votedFor == vote.from()) && upToDate(vote)) {
            votedFor = vote.from();
            grant = true;
            persistState();
            resetElectionDeadline(nowMs);
        }
        return new RaftMessage.RequestVoteResponse(id, vote.from(), currentTerm, grant);
    }

    private void onRequestVoteResponse(RaftMessage.RequestVoteResponse response, long nowMs) {
        if (response.term() > currentTerm) {
            becomeFollower(response.term(), nowMs);
            return;
        }
        if (role != Role.CANDIDATE || response.term() != currentTerm || !response.voteGranted()) {
            return;
        }
        votes++;
        if (votes >= majority()) {
            becomeLeader(nowMs);
        }
    }

    private RaftMessage.AppendEntriesResponse onAppendEntries(RaftMessage.AppendEntries append, long nowMs) {
        if (append.term() < currentTerm) {
            return new RaftMessage.AppendEntriesResponse(id, append.from(), currentTerm, false, 0, 0);
        }
        if (append.term() > currentTerm || role != Role.FOLLOWER) {
            becomeFollower(append.term(), nowMs);
        }
        leaderId = append.from();
        resetElectionDeadline(nowMs);
        if (!matches(append.prevLogIndex(), append.prevLogTerm())) {
            long conflict = Math.min(append.prevLogIndex(), effectiveLastIndex() + 1);
            return new RaftMessage.AppendEntriesResponse(id, append.from(), currentTerm, false, 0, conflict);
        }
        long index = append.prevLogIndex();
        // Find the first divergent or missing entry, then write the whole
        // suffix with ONE force (the follower must be durable before answering).
        List<LogEntry> entries = append.entries();
        int suffixStart = -1;
        for (int i = 0; i < entries.size(); i++) {
            index++;
            if (index <= log.lastIndex() && index > snapshotIndex) {
                if (log.termAt(index) != entries.get(i).term()) {
                    suffixStart = i;
                    break;
                }
            } else if (index > log.lastIndex()) {
                suffixStart = i;
                break;
            }
        }
        if (suffixStart >= 0) {
            log.truncateFrom(append.prevLogIndex() + suffixStart + 1);
            log.appendBatched(entries.subList(suffixStart, entries.size()));
            flushLog();
        }
        if (append.leaderCommit() > commitIndex) {
            commitIndex = Math.min(append.leaderCommit(), effectiveLastIndex());
        }
        return new RaftMessage.AppendEntriesResponse(
                id, append.from(), currentTerm, true, effectiveLastIndex(), 0);
    }

    private void onAppendEntriesResponse(RaftMessage.AppendEntriesResponse response, long nowMs) {
        if (response.term() > currentTerm) {
            becomeFollower(response.term(), nowMs);
            return;
        }
        if (role != Role.LEADER || response.term() != currentTerm) {
            return;
        }
        int slot = peerSlot(response.from());
        lastAckTerm[slot] = response.term();
        lastAckMs[slot] = nowMs;
        if (response.success()) {
            matchIndex[slot] = Math.max(matchIndex[slot], response.matchIndex());
            nextIndex[slot] = matchIndex[slot] + 1;
            advanceCommit();
            checkConfirmations(nowMs);
        } else {
            long next = response.conflictIndex() > 0 ? response.conflictIndex() : nextIndex[slot] - 1;
            nextIndex[slot] = Math.max(1, next);
            sendAppend(response.from());
        }
    }

    private RaftMessage.InstallSnapshotResponse onInstallSnapshot(RaftMessage.InstallSnapshot snapshot, long nowMs) {
        if (snapshot.term() < currentTerm) {
            return new RaftMessage.InstallSnapshotResponse(id, snapshot.from(), currentTerm);
        }
        if (snapshot.term() > currentTerm) {
            becomeFollower(snapshot.term(), nowMs);
        }
        leaderId = snapshot.from();
        resetElectionDeadline(nowMs);
        snapshotIndex = snapshot.lastIncludedIndex();
        snapshotTerm = snapshot.lastIncludedTerm();
        snapshotBytes = snapshot.data().clone();
        machine.restore(snapshot.data());
        lastApplied = snapshot.lastIncludedIndex();
        commitIndex = Math.max(commitIndex, snapshot.lastIncludedIndex());
        log.compactThrough(snapshot.lastIncludedIndex());
        log.truncateFrom(snapshot.lastIncludedIndex() + 1);
        if (store != null) {
            store.persistSnapshot(snapshotIndex, snapshotTerm, snapshotBytes);
        }
        return new RaftMessage.InstallSnapshotResponse(id, snapshot.from(), currentTerm);
    }

    private void becomeFollower(long term, long nowMs) {
        failAllConfirmations();
        currentTerm = term;
        role = Role.FOLLOWER;
        votedFor = null;
        leaderId = null;
        persistState();
        resetElectionDeadline(nowMs);
    }

    private void becomeCandidate(long nowMs) {
        failAllConfirmations();
        currentTerm++;
        role = Role.CANDIDATE;
        votedFor = id;
        leaderId = null;
        votes = 1;
        persistState();
        resetElectionDeadline(nowMs);
    }

    private void becomeLeader(long nowMs) {
        role = Role.LEADER;
        leaderId = id;
        nextIndex = new long[peers.length];
        matchIndex = new long[peers.length];
        lastAckTerm = new long[peers.length];
        lastAckMs = new long[peers.length];
        Arrays.fill(nextIndex, effectiveLastIndex() + 1);
        Arrays.fill(matchIndex, 0);
        // A no-op in the current term lets the leader advance the commit index past
        // entries from previous terms, which makes leader-applied reads correct.
        log.append(new LogEntry(currentTerm, new byte[0]));
        // The forced append above also forced any deferred leader writes (file-wide force).
        unflushedEntries = 0;
        heartbeatDeadline = nowMs;
        replicateAll();
    }

    private void replicateAll() {
        for (int peer : peers) {
            if (peer != id) {
                sendAppend(peer);
            }
        }
        advanceCommit();
    }

    private void sendAppend(int peer) {
        int slot = peerSlot(peer);
        long next = nextIndex[slot];
        if (next <= snapshotIndex) {
            transport.send(new RaftMessage.InstallSnapshot(
                    id, peer, currentTerm, snapshotIndex, snapshotTerm, snapshotBytes));
            nextIndex[slot] = snapshotIndex + 1;
            return;
        }
        long prevIndex = next - 1;
        long prevTerm = termAt(prevIndex);
        List<LogEntry> entries = next <= log.lastIndex() ? log.entriesFrom(next) : List.of();
        transport.send(new RaftMessage.AppendEntries(
                id, peer, currentTerm, prevIndex, prevTerm, entries, commitIndex));
    }

    private void advanceCommit() {
        if (role != Role.LEADER) {
            return;
        }
        for (long index = effectiveLastIndex(); index > commitIndex; index--) {
            if (termAt(index) != currentTerm) {
                continue;
            }
            int count = 1;
            for (int i = 0; i < peers.length; i++) {
                if (peers[i] != id && matchIndex[i] >= index) {
                    count++;
                }
            }
            if (count >= majority()) {
                if (metrics != null) {
                    metrics.inc("raft_commits_total", index - commitIndex);
                }
                commitIndex = index;
                return;
            }
        }
    }

    private void applyCommitted() {
        while (lastApplied < commitIndex) {
            long next = lastApplied + 1;
            if (next <= snapshotIndex) {
                lastApplied = Math.min(commitIndex, snapshotIndex);
                continue;
            }
            machine.apply(next, log.entryAt(next).command());
            lastApplied = next;
        }
    }

    /** Completes pending ReadIndex confirmations whose answer is known at {@code nowMs}. */
    private void checkConfirmations(long nowMs) {
        if (pendingConfirmations.isEmpty()) {
            return;
        }
        Iterator<PendingConfirmation> it = pendingConfirmations.iterator();
        while (it.hasNext()) {
            PendingConfirmation pending = it.next();
            Boolean result;
            if (role != Role.LEADER || nowMs >= pending.deadlineMs) {
                result = false;
            } else if (commitIndexTerm() == currentTerm
                    && lastApplied >= pending.targetCommitIndex
                    && freshAcknowledgements(pending) >= majority()) {
                result = true;
            } else {
                continue;
            }
            it.remove();
            if (metrics != null) {
                metrics.inc(result ? "raft_read_index_confirmations_total" : "raft_read_index_failures_total");
            }
            pending.future.complete(result);
        }
    }

    /**
     * Peers, self included, that acknowledged this leader's <em>current term</em>
     * after the confirmation was registered. Storing {@code matchIndex} is not
     * enough: acknowledgments from before a partition must not count, or a
     * partitioned leader would confirm against its own stale counters.
     */
    private int freshAcknowledgements(PendingConfirmation pending) {
        int count = 1;
        for (int i = 0; i < peers.length; i++) {
            if (peers[i] != id && lastAckTerm[i] == currentTerm && lastAckMs[i] >= pending.startMs) {
                count++;
            }
        }
        return count;
    }

    /** Persists the current term/vote pair if a store was configured. */
    private void persistState() {
        if (store != null) {
            store.persistState(currentTerm, votedFor);
        }
    }

    /** Fails every pending ReadIndex confirmation; used when leaving ROLE_LEADER. */
    private void failAllConfirmations() {
        if (pendingConfirmations.isEmpty()) {
            return;
        }
        for (PendingConfirmation pending : pendingConfirmations) {
            if (metrics != null) {
                metrics.inc("raft_read_index_failures_total");
            }
            pending.future.complete(false);
        }
        pendingConfirmations.clear();
    }

    private boolean matches(long index, long term) {
        if (index == 0) {
            return term == 0;
        }
        if (index == snapshotIndex) {
            return term == snapshotTerm;
        }
        if (index < snapshotIndex) {
            return false;
        }
        return index <= log.lastIndex() && log.termAt(index) == term;
    }

    private boolean upToDate(RaftMessage.RequestVote vote) {
        long lastTerm = effectiveLastTerm();
        long lastIndex = effectiveLastIndex();
        if (vote.lastLogTerm() != lastTerm) {
            return vote.lastLogTerm() > lastTerm;
        }
        return vote.lastLogIndex() >= lastIndex;
    }

    private long effectiveLastIndex() {
        return Math.max(log.lastIndex(), snapshotIndex);
    }

    private long effectiveLastTerm() {
        long last = effectiveLastIndex();
        return termAt(last);
    }

    private long termAt(long index) {
        if (index == 0) {
            return 0;
        }
        if (index == snapshotIndex) {
            return snapshotTerm;
        }
        return log.termAt(index);
    }

    private int majority() {
        return peers.length / 2 + 1;
    }

    private int peerSlot(int peer) {
        for (int i = 0; i < peers.length; i++) {
            if (peers[i] == peer) {
                return i;
            }
        }
        throw new IllegalArgumentException("unknown peer " + peer);
    }

    private void resetElectionDeadline(long nowMs) {
        long span = ELECTION_MAX_MS - ELECTION_MIN_MS + 1;
        long jitter;
        if (electionSeed == null) {
            jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(span);
        } else {
            jitter = Math.floorMod(electionSeed + id * 31L + currentTerm * 17L, span);
        }
        electionDeadline = nowMs + ELECTION_MIN_MS + jitter;
    }
}
