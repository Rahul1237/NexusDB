# Consistency model

Status: `LocalEngine` with `sync=always` recovers a committed `put`, `delete`, and `compareAndSet`. Gets and scans share a read lock. `sync=grouped` can lose a put that already returned. A Raft group is implemented over `nexus-rpc` and `nexus-raft`: quorum commits, follower rejection, leader failover, dedup, snapshots, and **ReadIndex (linearizable) reads** are covered by `ReplicatedClusterTest` and `ReadIndexTest`. A tree opened without a redo log can still tear a multi-page update. The binding decision remains [ADR 0003](adr/0003-consistency-claims.md).

A single caller observes a replaced key as one cell, and a scan includes its start bound and excludes its end bound. Those behaviors are tested. The statements below are the guarantees later phases are allowed to claim after their tests pass.

## One node

| Operation | Guarantee, once the named phase has passing tests |
| --- | --- |
| Put, delete, compare-and-set | The key ends in the previous committed state or the new state. A crash does not leave a split half-applied. |
| Acknowledged mutation with `sync=always` | The commit record is in the prefix that `force` returned. |
| Acknowledged mutation with `sync=grouped` | The record may still be only in process memory. |
| Get | Returns a committed value, or absence. |
| Scan | Stable for the duration of the call, because the read lock is held. Long scans block writers. |

There is no multi-key atomic batch.

## A Raft group

| Operation | Guarantee |
| --- | --- |
| Acknowledged mutation | Persisted by a majority and applied on the node that returned success |
| Mutation while a majority is unreachable | `UNAVAILABLE`. The write is not acknowledged |
| Leader-applied get | Phase 9 mechanism: served by the leader once it commits an entry from its own term and applies the commit index. Superseded by ReadIndex |
| ReadIndex get | **Linearizable.** The leader registers a read index = commit index, confirms a heartbeat round with a majority (acks after registration), waits until applied, then reads. A partitioned former leader fails confirmation (`UNAVAILABLE`) instead of serving its stale value — `ReadIndexTest.partitionedLeaderFailsAndItsValueIsStale` proves it in the simulator |
| Follower get or put | Rejected, with a leader hint when the follower knows one |

Clients that retry use the same `client_id` and `request_id`. Duplicate suppression holds for ids still inside the configured window and is replicated with the state machine.

## Several shards

Each shard is its own Raft group. A write is atomic on one key in one shard. There is no atomic write across shards. A shard without a quorum rejects its own writes while other shards continue.

## What is intentionally unclaimed

Snapshot isolation across keys, read-your-writes on a follower, and durability of `sync=grouped` across power loss.
