# Architecture

Status: accepted design; the page file, the buffer pool, the B+ tree, the local write-ahead log, Raft replication (durable log, durable term/vote/snapshot, journaled dedup), ReadIndex (linearizable) reads, static sharding with client-side routing, hand-rolled metrics exposition, a Compose cluster file, JMH/YCSB-style benchmarks, and Terraform configuration are implemented and tested. The Docker image build/boot and `terraform fmt`/`validate` were not verified on the development machine (see Operations).

NexusDB is a single process that embeds a page-oriented key-value engine and a Raft state machine. The first finished milestone is a local engine. Replication is added only after that engine recovers from crashes. Static sharding is added only after one Raft group is tested.

## Modules

Maven modules match dependency direction, not a one-class-per-module split.

```text
nexus-common
    ^
    ├── nexus-storage
    ├── nexus-raft
    └── nexus-client

nexus-rpc
    ^
    ├── nexus-client
    │
    └── nexus-server ──► nexus-storage, nexus-raft

nexus-benchmark ──► nexus-storage

integration-tests ──► nexus-client, nexus-server
```

`nexus-raft` does not depend on `nexus-storage`. The server module is the only place that applies a committed Raft entry to the local engine. That keeps the consensus simulator free of disk and page layout.

gRPC uses the shaded Netty transport. The storage path uses `java.nio` `FileChannel`. There is no second application protocol.

Packages inside `nexus-storage` are `page`, `buffer`, `btree`, `wal`, and `engine`. They stay in one jar because they share the write-ahead rule below.

## On-disk files

A data directory contains:

| File | Role |
| --- | --- |
| `pages.db` | Array of 4096-byte pages |
| `wal.log` | Storage redo log |
| `raft.log` | Raft entries: `[len][index][term][payload][crc]` per entry, forced before acknowledgment |
| `raft.state` | Raft persistent state: `currentTerm`, `votedFor`, CRC-protected |
| `raft.snapshot` | Last Raft snapshot (index, term, `KvStateMachine` image), CRC-protected |
| `kv-dedup.log` | Apply cursor + dedup window journal, one forced record per applied index |

`pages.db` layout, format version 1, little-endian:

| Page | Contents |
| --- | --- |
| 0 | Meta page: magic `NXDB`, format version, page size, page count, root page id, last checkpoint log sequence number, CRC32C |
| 1 | The only allocation bitmap. Format version 1 covers 32480 page ids |
| remaining | Internal B+ tree nodes and leaves |

Every page stores its id, type, cell count, free-space bounds, and page log sequence number. The last four bytes are CRC32C over the preceding 4092 bytes. Byte offsets are in [storage-engine.md](storage-engine.md). A bad checksum on a page that the bitmap says is allocated refuses startup. `LocalEngine` redoes a committed tree update from `wal.log`. A crash during `allocate` can still leave a blank allocated page that no committed record names. A tree opened without a redo log does not get that recovery.

Leaf and internal pages use a slot directory that grows backward from the end of the usable space. Key order is unsigned lexicographic order.

Format version 1 limits:

| Field | Limit |
| --- | --- |
| Key | 256 bytes, empty key rejected |
| Value | 1024 bytes, empty value stored |
| Page | 4096 bytes |

Two maximum-size cells fit in one leaf, so a split is defined. Overflow pages are a later format version.

## Write path on one node

`LocalEngine` runs concurrent gets and scans under a shared read lock. A mutation takes the write lock for the whole call. The shared tree lock is described in [concurrency.md](concurrency.md).

1. The tree updates private page copies.
2. The journal appends one redo image per changed page, then allocation, new-root, and free records as needed, then a commit record.
3. When durability mode is `sync=always`, the log is forced before those pages are published. The call returns after that force.
4. The pages are copied into the buffer pool and marked dirty. A put does not flush them.

The engine's flusher writes a dirty page only when its page log sequence number is greater than 0 and at or below the last commit record inside the forced prefix. A buffer pool built with another flusher does not apply that rule. `PageStore.write` still forces `pages.db` when a write is allowed. See [ADR 0006](adr/0006-buffer-pool.md) and [wal-recovery.md](wal-recovery.md).

`sync=grouped` leaves records in the process buffer. `force`, `checkpoint`, and `close` write that buffer. There is no timer thread. A grouped put that returns can be absent after a crash. The default mode is `sync=always`.

A get or a scan holds the engine read lock and the tree read lock until it returns. Writers wait for that scan.

## Recovery

`LocalEngine.open` replays `wal.log` before it builds the buffer pool. A checkpoint log sequence number of 0 starts after the 8-byte log header. A torn tail or an uncommitted suffix is truncated. A bad checksum with a valid record after it refuses startup. Redo replaces a page when the record's log sequence number is newer than the page. The tested crash points are in [wal-recovery.md](wal-recovery.md).

A checkpoint forces the log, flushes dirty pages, appends a checkpoint record, forces that record, and stores its offset in the meta page. Fuzzy checkpoints are out of scope.

The crash tests drop bytes that were never forced and drop cached pages without writing them. They do not model a disk that writes a buffer before `force`.

## Replicated write path

The Raft log and the storage WAL do different jobs. The storage WAL makes a multi-page B+ tree update crash-safe on one disk. The Raft log makes an operation durable on a majority of voters. Replicated mode forces both. That cost stays until a benchmark measures it.

A client put:

1. Reaches a node. A follower returns `FAILED_PRECONDITION` and a leader hint when it has one. The first network version does not proxy.
2. The leader appends the command and waits until a majority has persisted it.
3. The leader applies the command to the local engine and then returns.

If leadership is lost before that point, the client receives `UNAVAILABLE` and retries the same `client_id` and `request_id`.

## Reads

Reads are served by the leader through ReadIndex (linearizable): the leader captures its commit index as the read index, confirms a heartbeat round with a majority (acknowledgments received after registration — stale counters from before a partition do not count), waits until its apply index catches the commit index and a commit from its own term exists, then reads. If the majority cannot be reached (e.g., the leader was partitioned), the read fails with `UNAVAILABLE` instead of returning a stale value. The partitioned stale-leader case is a simulator test (`ReadIndexTest.partitionedLeaderFailsAndItsValueIsStale`).

Clock leases are not the read protocol. Timeouts affect election and heartbeats only.

## Raft commit rule

A leader advances its commit index using a majority count only for a log entry from its current term. An entry from an older term becomes committed only when a later entry from the current term is committed and the log prefix is covered by that decision. The deterministic simulator has to include the case where counting replicas of an older term would elect a leader that overwrites those entries.

## Partitioning

Implemented: keys are routed with a consistent hash ring
([sharding.md](sharding.md)):

- A 64-bit non-cryptographic hash (FNV-1a + Murmur3 finalizer) implemented
  in this repository, with distribution tests.
- A fixed number of shards, each an independent Raft group.
- 128 virtual nodes per shard.
- Membership comes from a configuration file (`shard 0: host:port ...`).
- Routing is client-side (`ShardedClient`); scans fan out and merge.

Moving a range between shards is out of scope. A shard that lacks a quorum rejects writes on its key range. Other shards are unaffected.

## API

Local operations: `put`, `get`, `delete`, `compareAndSet`, `scan(startInclusive, endExclusive, limit)`.

gRPC service `NexusKv` exposes those operations. A missing key is a successful get with `found=false`. An oversized key or value is `INVALID_ARGUMENT`. Quorum loss is `UNAVAILABLE`.

Replicated mutations carry `client_id` and a monotonic `request_id`. The state machine stores the latest response per client inside its snapshot. The remembered window is fixed and documented. A retry inside the window returns the saved response. A retry after the id has been forgotten can execute again.

The server binds to `127.0.0.1` by default and rejects messages above a small configured cap. There is no authentication. The network is assumed to be trusted.

## Failure assumptions

Nodes crash and restart. The network may drop, delay, duplicate, and reorder messages. The last page or WAL write may tear; the checksum defines the readable prefix. Disks that report a successful force and then lose the bytes, and faults that produce a valid checksum over the wrong bytes, are outside the model. Byzantine behavior is outside the model.

## Operations

Metrics are hand-rolled: `MetricsRegistry` (in `nexus-common`) exposes
Prometheus-format text from a tiny `jdk.httpserver` endpoint at
`/metrics`, started when `NEXUSDB_METRICS_PORT` is set (or via
`startMetrics(port)`). The Prometheus Java client is not a dependency:
`prometheus-metrics-core` 1.10.0 was listed with CVE-2026-102554 on
1 Dec 2026, so exposition is plain text written by the repository's own
code. A Compose file ([compose.yaml](../compose.yaml)) and Terraform
configuration ([ops/terraform](../ops/terraform)) describe the same
cluster for local and AWS deployments.

Verification on this machine: `docker compose config` parses cleanly but
the Docker daemon never came up (Docker Desktop stayed on first-run),
so the image build and boot are unverified here — that is open work,
not a measured result. Terraform is not installed here either, so
`fmt`/`validate` were not run; the HCL only parses
(`python-hcl2`). `terraform apply` is never run without explicit
approval.

## Non-goals

SQL and secondary indexes. Multi-key and distributed transactions. Full ARIES undo and fuzzy checkpoints. Overflow pages and reverse scans. Latch coupling, unless a measured profile shows the tree lock dominates. Authentication and TLS. Gossip, online resharding, and follower reads. Published comparisons against another database.

## Phase order

1. Foundation (implemented).
2. Page store (implemented).
3. Buffer pool (implemented).
4. B+ tree (implemented).
5. Write-ahead log, recovery, and the local engine, including compare-and-set (implemented).
6. Tree read/write lock (implemented).
7. Single-node gRPC, client, and CLI (implemented).
8. Raft core and the deterministic simulator (implemented).
9. Replicated key-value, failover, logical snapshots, idempotency, and ReadIndex linearizable reads (implemented).
10. Static shards, metrics, Compose, benchmarks, and Terraform configuration (implemented; image build/boot and Terraform fmt/validate not verified on the dev machine — see Operations).
11. Restart durability: Raft term/vote/log/snapshot persisted, dedup journal, same-directory restarts (implemented).
12. Group commit: batched `raft.log` fsyncs on the leader (tick/cap) and one force per accepted AppendEntries on followers (implemented).

Each phase stops for review. A claim is added to the status table only after the test that supports it has been run.
