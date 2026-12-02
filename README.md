# NexusDB

NexusDB is a key-value database written for Java 21. The storage engine, B+ tree, buffer pool, write-ahead log, and Raft protocol are being built in this repository. Phase 9 added replicated key-value over gRPC with failover, snapshots, and client idempotency. Phase 10 added static sharding with client-side routing, hand-rolled metrics, a Compose cluster file, JMH and YCSB-style benchmarks with a first published run, and Terraform configuration for AWS. Phase 11 adds ReadIndex, making reads linearizable. Phase 12 persists Raft term, vote, log, and snapshots to disk, journals the dedup cursor, and allows replicated nodes to restart on the same directory. Phase 13 batches `raft.log` fsyncs (group commit): the leader forces at most once per tick or 64 entries, and a follower forces once per accepted AppendEntries instead of once per entry.

## Status

| Area | Status |
| --- | --- |
| Maven reactor, wrapper, smoke test, CI workflow | Implemented. GitHub Actions runs `verify` on `main` — see the Actions tab on GitHub. |
| Page store | Implemented and tested. Clean reopen and checksum rejection are covered by `PageStoreTest`. A crash during `allocate` can leave a blank allocated page. The log does not undo it. |
| Buffer pool | Implemented and tested. Pin, LRU eviction, and flush-before-reuse are covered by `BufferPoolTest`. The local engine's flusher refuses a page whose commit is not yet durable. |
| B+ tree | Implemented and tested. `put`, `get`, `delete`, `scan`, and `compareAndSet` are covered by `BplusTreeTest` and a `TreeMap` property. A tree with no redo log does not recover a crash. |
| Write-ahead log and crash recovery | Implemented and tested for one process. `LocalEngineTest` covers a crash before force, a crash after force before page flush, a torn tail, a bad checksum before a later record, an empty value, a second open, grouped sync, a checkpoint, and compare-and-set. Grouped sync is not power-fail durable. |
| Concurrent local engine | Implemented and tested. Gets and scans share a read lock. Mutations take the write lock. `BplusTreeConcurrencyTest` and `LocalEngineConcurrencyTest` cover shared readers, a waiting writer, concurrent writers of distinct keys, and a rejected key that does not keep the lock. |
| gRPC, client, CLI | Implemented for one node. `NexusServerTest` and `SingleNodeRpcTest` cover put, get, delete, compare-and-set, scan, oversized keys, and reopen. Default bind is `127.0.0.1`. No authentication. |
| Raft, replication, snapshots | Implemented and tested. `RaftSimulatorTest` covers the core; `ReadIndexTest` covers ReadIndex confirmation and the partitioned stale leader; `ReplicatedClusterTest` runs three nodes over gRPC and covers commit, follower rejection, failover, CAS idempotency, minority partition, snapshot catch-up, a single-node cluster, and a same-directory restart. The Raft log, term/vote, and snapshots are durable (`raft.log`/`raft.state`/`raft.snapshot`); the dedup cursor is journaled (`kv-dedup.log`). |
| Restart durability | Implemented. A node closed and reopened on its own directory rejoins with its term, vote, log entries, apply cursor, and dedup window. Torn log tails truncate; a bad checksum with a valid successor refuses startup. The one exception to exactly-once is a single in-flight apply whose journal force had not returned before a crash (see [replicated-kv.md](docs/replicated-kv.md)). |
| Group commit | Implemented. `raft.log` forces are batched: the leader flushes at most once per tick or 64 proposals; a follower forces once per accepted AppendEntries before responding. `raft_log_flushes_total` and `raft_log_unflushed_entries` are exposed on `/metrics`. The apply path still forces the WAL and dedup journal per entry. |
| Linearizable reads | Implemented (ReadIndex). The classic stale-reader gap is closed; the project now claims linearizability per ADR 0003. |
| Consistent hashing and static shards | Implemented and tested. `HashRing` (128 vnodes/shard) + `ShardConfig` + client-side `ShardedClient`; `ShardedClusterTest` runs two shards × three nodes and proves quorum loss is contained to one shard. See [docs/sharding.md](docs/sharding.md). |
| Metrics | Implemented. Hand-rolled `MetricsRegistry` + `/metrics` endpoint (`NEXUSDB_METRICS_PORT`), no Prometheus dependency. |
| Benchmarks | First run published: [docs/results/2026-12-01-local-run.md](docs/results/2026-12-01-local-run.md) (local, `Sync.ALWAYS`; ~34k read-only ops/s, fsync-bound writes). |
| AWS | Terraform configuration only ([ops/terraform](ops/terraform)); `fmt`/`validate` not run (not installed here) and no resources deployed. |

Single-key atomicity across a crash is tested for `LocalEngine` with `sync=always`. Concurrent gets and scans share a read lock. Replicated reads are linearizable via ReadIndex and are specified in [docs/consistency-model.md](docs/consistency-model.md).

## Build

Requirements: JDK 21 or newer, and network access on the first run so the wrapper can download Maven 3.10.2. Maven does not need to be installed. The compiler `--release` is 21, including when the running JDK is newer.

```text
mvnw.cmd verify
```

On macOS or Linux:

```text
./mvnw verify
```

The smoke test checks that the JVM is Java 21 or newer and that the test class file is major version 65. JaCoCo writes a report under each module's `target/site/jacoco`. There is no coverage gate.

## Layout

| Module | Depends on | Contents today |
| --- | --- | --- |
| `nexus-common` | — | Errors, CRC32C, shard hashing and config, metrics registry |
| `nexus-storage` | common | Page file, buffer pool, B+ tree, write-ahead log, and local engine |
| `nexus-raft` | common | Raft node, durable log and persistent state, map state machine, deterministic simulator |
| `nexus-rpc` | — | `NexusKv` and `Raft` protobuf and generated stubs |
| `nexus-server` | storage, raft, rpc | Single-node and replicated gRPC servers over `LocalEngine` |
| `nexus-client` | rpc, common | Blocking client, `Cli`, and `ShardedClient` |
| `nexus-benchmark` | storage | JMH micro-benchmarks and YCSB-style `WorkloadRunner` |
| `integration-tests` | client, server | Single-node, replicated-cluster, and sharded-cluster tests |

`docs/` holds the design.

## Design

The accepted design is [docs/architecture.md](docs/architecture.md). Decisions that later code has to preserve:

- [ADR 0001](docs/adr/0001-module-boundaries.md) — module boundaries, one storage engine, Raft isolated from the B+ tree
- [ADR 0002](docs/adr/0002-redo-only-recovery.md) — redo-only, no-steal, no-force, one writer
- [ADR 0003](docs/adr/0003-consistency-claims.md) — quorum writes, ReadIndex linearizable reads
- [ADR 0004](docs/adr/0004-dependency-versions.md) — versions locked on 1 Dec 2026
- [ADR 0005](docs/adr/0005-page-file-layout.md) — 4096-byte pages, one bitmap, CRC32C, strict open
- [ADR 0006](docs/adr/0006-buffer-pool.md) — fixed frames, LRU of unpinned pages, flush before reuse
- [ADR 0007](docs/adr/0007-btree-cells.md) — unsigned keys, slotted cells, split and merge

## What this phase does not do

It does not migrate or rebalance keys, run membership changes live, replicate across shards, or publish replicated-run performance numbers. Grouped sync is not power-fail durable. The latest `mvn verify` result is in [docs/ai-development-log.md](docs/ai-development-log.md).
