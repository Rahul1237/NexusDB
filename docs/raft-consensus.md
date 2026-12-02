# Raft consensus

Status: implemented in `nexus-raft` with a deterministic simulator. Covered by `RaftSimulatorTest` and (for the durable form) `FileRaftLogTest`, `FilePersistentStateTest`, and `RaftNodeDurabilityTest`. The module does not depend on storage. `nexus-server` applies committed commands to `LocalEngine` through `KvStateMachine`; see [replicated-kv.md](replicated-kv.md).

## Scope of the module

`nexus-raft` implements leader election, log replication, commit, and snapshot installation against:

- a durable Raft log (`RaftLog`), either `InMemoryRaftLog` for the simulator or `FileRaftLog` for production (`raft.log`)
- durable persistent state (`PersistentState`), either in memory or `FilePersistentState` (`raft.state`, `raft.snapshot`)
- a state machine with `apply`, `snapshot`, and `restore` (`InMemoryMapStateMachine` for tests)

## Protocol choices

- `currentTerm` and `votedFor` are treated as durable before a vote or append response is sent.
- Election timeouts are randomized in 150–300 ms. Heartbeats are 50 ms. The simulator injects a virtual clock.
- A candidate increments the term, votes for itself, and becomes leader only with a majority.
- A new leader appends an empty no-op in its own term and replicates it like any other entry. State machines skip empty commands. The no-op lets the commit index pass entries from previous terms; reads wait for a current-term commit and a ReadIndex confirmation (fresh majority acks after registration) before serving.
- ReadIndex confirmation (`RaftNode.confirmLeadership`) counts only AppendEntries acknowledgments received after registration, so a partitioned leader cannot confirm against stale counters.
- A leader advances the commit index only for an entry from its current term.
- Conflicting follower suffixes are truncated and replaced.
- `InstallSnapshot` replaces the follower's state machine and compacted prefix.

Membership changes are out of scope. The voter set is fixed.

## Durable model

`RaftNode` accepts a `PersistentState` store (nullable for the simulator). What is persisted, and when:

- `currentTerm` and `votedFor` are written through `persistState` on every transition that assigns them — `becomeFollower`, `becomeCandidate`, and when a RequestVote grant is decided (before the response is sent). A restart cannot grant two votes in the same term.
- `FileRaftLog` appends one record per entry as `[len][index][term][payload][crc]` and forces the file **before** a follower acknowledges an AppendEntries or a leader exposes an index. A torn trailing record is truncated on open; a bad checksum with a valid record after it refuses startup.
- Snapshots are persisted (`raft.snapshot`) on `compact` and on `InstallSnapshot` acceptance, alongside the durable log compaction. On open, `commitIndex`/`lastApplied` are seeded to the snapshot index so a node never re-applies a compacted prefix.
- The log header records `firstIndex`, so recovery after compaction reproduces the same first-index invariant as the in-memory log.

Remaining risks: the torn-write model is the same as the storage WAL's (a disk that loses a forced buffer, or writes a valid checksum over wrong bytes, is outside the model). The microscopic window in the dedup journal (engine put durable, journal force not yet returned) is documented in `docs/replicated-kv.md`.

### Group commit (fsync batching)

Both roles batch `raft.log` forces:

- A **follower** that accepts an AppendEntries suffix writes every entry first, then forces **once**, before answering. One force per RPC, not per entry (`RaftNode.onAppendEntries`).
- The **leader** writes proposals eagerly and defers its own force: `propose` appends without forcing and flushes at most every tick, or when `MAX_BATCH_ENTRIES` (64) entries are pending. This is safe because Raft's durability rule binds the <em>acknowledging</em> party: a follower forces before its success response, and a commit needs a majority of those responses. The leader's own copy may lag one batch behind the commit index (`raft_log_unflushed_entries` reports it; `raft_log_flushes_total` counts the forces). The only thing that can tear the deferred tail is a power loss — outside the model, and on open the same CRC rule truncates it. `FileRaftLog.close()` forces, so graceful shutdown keeps the whole log.

`GroupCommitTest` asserts the leader forces once per tick for three proposals, and once at the cap without a tick (`FileRaftLog.forceCount` counts forces); `FileRaftLogTest.batchedAppendsWriteEagerlyAndForceOnce` covers the batch write itself. The simulator tests are unchanged: in-memory logs never pay the force, and commit semantics are untouched.

## Simulator

`RaftSimulator` is single-threaded. It can delay messages and cut partitions. Each failed assertion should include the seed.

Scenarios covered by `RaftSimulatorTest`:

- A quiet cluster elects one leader
- Split votes eventually yield one leader
- A leader crash keeps committed entries
- A minority partition does not commit
- A follower with a conflicting suffix converges
- An old-term entry is not committed by replication count alone
- Duplicate AppendEntries are idempotent
- A slow follower installs a snapshot and catches up

ReadIndex scenarios are covered by `ReadIndexTest` (the same simulator):

- A majority confirms the leader's term and the read proceeds
- A partitioned leader fails confirmation and still holds its stale value
- A follower confirms false without waiting
- A single node self-confirms

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing this code.

- [ ] `votedFor` is persisted before the vote response is sent
- [ ] A peer with a stale term steps down and adopts the newer term
- [ ] The election restriction is enforced
- [ ] Commit index never moves backward
- [ ] Applied indexes never skip a committed entry
- [ ] The Figure-8 style scenario is a test with a fixed seed
- [ ] A restarted node still refuses a second vote in the same term (`RaftNodeDurabilityTest`)
- [ ] Leader fsyncs are batched per tick and cap, and no latency or commit-semantics regression appears (`GroupCommitTest`)
