# Replicated key-value

Status: implemented. Covered by `ReplicatedClusterTest` (three real
nodes over gRPC, including a restart that reopening the same directory),
`ReadIndexTest` (ReadIndex + partitioned stale leader, simulator),
`KvStateMachineTest`, `KvStateMachineJournalTest`, and
`ReplicatedCommandTest`.

## Nodes and services

`io.nexusdb.server.ReplicatedServer` is one node: a gRPC server that serves
`NexusKv` and the `Raft` service on one port, a `KvStateMachine` over a
`LocalEngine`, and a `RaftNode` ticking every 15 ms. `create(dir, selfId,
host, port)` opens an existing data directory (`LocalEngine.open`) when
`pages.db` is present and creates one otherwise; the Raft log, persistent
state, snapshot, and dedup journal are opened from the same directory and
recovered. A restart therefore rejoins with the same term, vote, log, and
apply cursor. `configurePeers(List<Peer>)` then creates the transport and
node; the list must include the node itself.

Start a node from the command line:

```text
java ... ReplicatedServer <dataDir> <selfId> <host> <port> <id=host:port,...>
```

## Raft over gRPC

`nexus_raft.proto` defines unary `RequestVote`, `AppendEntries`, and
`InstallSnapshot`, served on the same port as `NexusKv`. The proto request
has no `to` field; the receiver addresses replies to the sender by
construction (`RaftGrpcService` sets `to = 0`, `RaftNode` does not check it).

`GrpcRaftTransport` holds one async stub per peer (5 s deadline) and delivers
responses back into the local node. Response delivery is dropped when it
arrives as an RPC result instead (`RaftGrpcService` returns the `handle*`
result directly). Transport errors are ignored: heartbeats and election
timeouts retry.

## Command codec and state machine

`ReplicatedCommand` is one mutation as stored in a Raft log entry: an op
(`PUT`, `DELETE`, `CAS`), `client_id`, `request_id`, key, nullable expected,
and nullable update (`update` holds the value for `PUT`). `encode`/`decode`
use length-prefixed UTF-8 and reject trailing bytes as corruption.

`KvStateMachine` applies committed entries to one `LocalEngine` in order:

- index `<= lastApplied` is ignored; a gap throws `IllegalStateException`.
- a `client_id`/`request_id` still inside the dedup window is not executed
  twice; the saved result byte is returned instead.
- the window keeps the last 1024 results in arrival order (`DEFAULT_WINDOW`);
  a retry after eviction executes again.
- result bytes: `PUT` empty, `DELETE` removed ? 1 : 0, `CAS` applied ? 1 : 0.
- empty commands are the leader's no-op; they advance the index only.
- `snapshot()` is logical: `lastApplied`, every key/value pair, and the dedup
  window. `restore()` replaces the engine contents and the window.

### Dedup journal (`kv-dedup.log`)

When `KvStateMachine` is constructed with a journal path (as
`ReplicatedServer` does), every applied index is journaled after the engine
operation, one record per index, force-synced before the apply returns.
Replay rebuilds the apply cursor and the dedup window in arrival order, so a
restart does not re-execute in-window commands and does not resurrect
results it had already forgotten. The journal compacts (rewrites from the
last applied index) when the record count exceeds twice the window.

Residual window, documented in `DedupJournal`: the engine is durable under
`sync=always` before the journal record is forced. A crash in between leaves
the mutation in the tree but the cursor behind it; on restart that one
command re-executes once. `PUT`/`DELETE` are idempotent, and a retried `CAS`
could observe `not-applied` — the window is a single in-flight apply, on the
order of one page force, and a retried client command with the same
`client_id`/`request_id` is the only way to observe it.

## Mutation flow

`ReplicatedKvService` rejects a mutation with an empty `client_id` as
`INVALID_ARGUMENT`, and validates key/value sizes before proposing. On a
follower it returns `FAILED_PRECONDITION` with `not leader; leader=<host:port>`
when it knows the leader. On the leader it proposes, then waits up to 2 s for
apply: on success it returns the result recorded for that client id; if
leadership is lost it returns `UNAVAILABLE`. A mutation that never reaches a
majority returns `UNAVAILABLE` — writes are rejected without quorum.

Proposals use group commit (see [raft-consensus.md](raft-consensus.md)):
the leader's `raft.log` write is not forced per proposal; every follower
forces once per AppendEntries it accepts, so the round trip the client
waits on is unchanged and serial write latency does not move. The remaining
per-write forces on the apply path are the storage WAL and the dedup journal,
each forced once per applied entry (`sync=always`) — see the Limitations
follow-on in the AI log.

`NexusClient` attaches a random `client_id` per instance and a monotonic
`request_id` per mutation. Explicit-id overloads exist for tests that retry
on purpose. `NexusClient.leaderHintOf` parses the hint out of a
`FAILED_PRECONDITION` status description.

## Reads

Reads are leader-applied with ReadIndex (linearizable). A follower rejects
reads with `FAILED_PRECONDITION`. On the leader, a read:

1. registers a read index = the current commit index and confirms leadership
   (`RaftNode.confirmLeadership`): a majority — leader included — must
   acknowledge the leader's current term **after registration** (fresh
   round-trips; acknowledgments from before a partition do not count), and
   the state machine must have applied the read index;
2. waits until the leader has committed an entry from its own term
   (`commitIndexTerm() == currentTerm()`), then reads the engine.

Step 2 matters after failover: a new leader cannot know which
previous-term entries are committed until it commits something of its
own, so it waits for its election no-op. Step 1 is what makes the read
linearizable: a partitioned former leader gets no fresh acknowledgments,
its confirmation fails, and the read returns `UNAVAILABLE` instead of
the value it still holds. The partitioned stale-leader case is proven
by `ReadIndexTest.partitionedLeaderFailsAndItsValueIsStale` (simulator).
See [consistency-model.md](consistency-model.md). See also the metrics
`raft_read_index_confirmations_total`, `raft_read_index_failures_total`,
and `kv_unavailable_total`.

## Election and replication behavior

- `RaftNode` appends an empty no-op on `becomeLeader` and replicates it like
  any other entry. This is the mechanism that lets the commit index pass
  previous-term entries and makes the read handshake above possible.
- Commit still advances only for current-term entries.
- Leaders do not step down on partition; a minority leader keeps its role but
  cannot commit, so mutations fail with `UNAVAILABLE`.

## Snapshots

`RaftNode.compact(index)` snapshots the state machine, persists the snapshot
to `raft.snapshot`, and compacts the local durable log via
`RaftLog.compactThrough`. `ReplicatedServer.compact`
is a thin delegate (test/operations hook). A follower whose `nextIndex` falls
at or below the leader's snapshot index receives `InstallSnapshot`; the
integration test restarts a follower on a closed member's address with a
fresh directory and verifies it converges through the snapshot. A separate
test restarts a node on its **original** directory and verifies it recovers
its term, log, and committed value without any snapshot.

## Limitations

- The apply path still forces the storage WAL and the dedup journal once per
  entry (`sync=always`); batching those is the next performance item.
  `raft.log` forces are already batched (see [raft-consensus.md](raft-consensus.md)).
- The Raft log is durable (`raft.log`); the dedup journal (`kv-dedup.log`)
  has the one-command microscopic window described above. A rejoining node
  converges from the leader's log, or from an `InstallSnapshot` when its
  `nextIndex` has compacted away.
- Reopening data directories in replicated mode works (engine + Raft state
  + journal + snapshot all recover). Changing the node identity (member id)
  inside a directory is still unsupported.
- Snapshots are logical (full scan); there is no incremental or on-disk Raft
  snapshot format.
- Idempotency beyond the 1024-result window re-executes.
- Single-port design mixes client and peer traffic; no auth, no TLS.
- Reads wait up to 2 s for read-index confirmation; on timeout the read
  fails with `UNAVAILABLE` (no stale value is ever served).

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing this code.

- [ ] A follower rejects reads and writes, and names the leader when it knows it
- [ ] A committed write is readable after the leader is closed and a survivor is elected
- [ ] A retried CAS returns the saved result and does not re-execute
- [ ] A minority leader cannot commit (`UNAVAILABLE`)
- [ ] A rejoining follower converges after the leader compacts its log
- [ ] The leader does not serve a read before committing an entry in its own term
- [ ] A partitioned former leader cannot confirm leadership and serves no stale read
