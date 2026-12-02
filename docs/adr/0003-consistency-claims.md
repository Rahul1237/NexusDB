# ADR 0003 — Consistency claims

Status: accepted (Phase 1). Implemented. Phase 11 added ReadIndex and the partitioned stale-leader test (`ReadIndexTest.partitionedLeaderFailsAndItsValueIsStale` in the deterministic simulator). The checklist below is still unchecked; no person has been recorded as reviewing it.

## Context

The replicated database must reject writes when a Raft quorum is unavailable. Read behavior is easy to over-claim. A leader-only read of local memory is not a linearizable read if a deposed leader still answers.

## Decision

Writes are acknowledged only after a majority of the Raft group has persisted the entry and the acknowledging node has applied it. A group that cannot contact a majority returns `UNAVAILABLE` for mutations. The client retries the same `client_id` and `request_id`.

The first read path was a leader-applied read (Phase 9):

- Followers reject reads.
- The leader waits until it has committed an entry from its own term (a no-op appended on election) and its apply index catches its commit index, then reads the state machine.
- A deposed leader could serve a stale read until it steps down.

Linearizability is now implemented with ReadIndex (Phase 11): the leader confirms a heartbeat round with a majority (acknowledgments received after registration, not stale counters), waits until that index is applied and a commit from its own term exists, then reads. `ReadIndexTest.partitionedLeaderFailsAndItsValueIsStale` proves a partitioned old leader cannot confirm and cannot serve the value it still holds. The README may call reads linearizable.

Timeouts are used for elections and heartbeats. They are not used as a lease that authorizes a read.

Idempotency state is part of the replicated state machine and is included in logical snapshots. The window is bounded. An id that has left the window can execute again. The size of the window is configuration, recorded next to the implementation.

A Raft leader commits an entry from an older term only by the usual prefix rule: the majority count that advances the commit index is taken on an entry from the leader's current term.

## Consequences

The system prefers consistency over write availability for a group that has lost quorum. Other shards, once partitioning exists, are independent groups. Follower reads are not offered.

## Manual review checklist

Unchecked. The protocol is implemented; no person has been recorded as reviewing it.

- [ ] A minority partition cannot advance the commit index.
- [ ] Two leaders are not both committing in the same term under the simulator's election rules.
- [ ] A conflicting follower suffix is overwritten using the Raft log-matching rules.
- [ ] The current-term commit rule is covered by a simulator scenario, not only by a comment.
- [ ] An acknowledged put is readable after the leader process is killed and a new leader is elected.
- [ ] A retried request id inside the window does not apply the mutation twice.
- [ ] Leader-applied reads are described with that name until the ReadIndex test passes.
