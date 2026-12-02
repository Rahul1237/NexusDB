# Metrics

Status: implemented. `MetricsRegistry` (`nexus-common`) is a hand-rolled,
dependency-free registry; servers expose Prometheus-format text at `/metrics`.
The Prometheus Java client is intentionally **not** a dependency:
`prometheus-metrics-core` 1.10.0 was listed with CVE-2026-102554 on
1 Dec 2026, so exposition is plain text written by the repository's own code.

This document is the complete reference for every series the code emits.
Counter and gauge names come from `MetricsRegistry` and are incremented in
`nexus-server` (`NexusKvService`, `ReplicatedKvService`) and `nexus-raft`
(`RaftNode`). There are **13 series** in total: 7 key-value and 6 Raft.

## How it is exposed

- Enable with the environment variable `NEXUSDB_METRICS_PORT=<port>`, or
  programmatically with `ReplicatedServer.startMetrics(port)` /
  `NexusServer.startMetrics(port)`. Each node's `/metrics` endpoint is served
  by `MetricsHttpServer`, using the same `MetricsRegistry` instance the
  node's services increment.
- Output is Prometheus text exposition format: for each series a `# TYPE
  <name> <counter|gauge>` line followed by `<name> <value>`. Series are
  sorted by name, so scrapes are deterministic. No `# HELP` lines are
  emitted (none are registered).
- Single-node mode increments only the `kv_*` counters. Replicated mode
  increments `kv_*` and `raft_*`.
- Type mistakes are rejected: names must match
  `[a-zA-Z_:][a-zA-Z0-9_:]*`; negative counter deltas throw. The registry is
  thread-safe (lock-free counter increments).

## The series

### Key-value operations (`nexus-server`)

| Name | Type | Emitted by | Meaning |
|---|---|---|---|
| `kv_put_total` | counter | `NexusKvService.put`, `ReplicatedKvService.put` | Puts served |
| `kv_get_total` | counter | `NexusKvService.get`, `ReplicatedKvService.get` | Gets served |
| `kv_delete_total` | counter | `NexusKvService.delete`, `ReplicatedKvService.delete` | Deletes served |
| `kv_cas_total` | counter | `NexusKvService.cas`, `ReplicatedKvService.cas` | Compare-and-set operations served |
| `kv_scan_total` | counter | `NexusKvService.scan`, `ReplicatedKvService.scan` | Scans served |
| `kv_unavailable_total` | counter | `ReplicatedKvService` | Requests that failed with `UNAVAILABLE`: quorum loss (a mutation that never reached a majority), leadership lost before commit, a get/scan whose ReadIndex confirmation never completed, or a leader that did not apply its commit index in time. **This is the primary "the cluster is unhealthy" signal.** |
| `kv_rejected_total` | counter | `ReplicatedKvService.requireLeader` | Requests rejected as not-the-leader (`FAILED_PRECONDITION`, with a leader hint when known). A spike usually means a client is talking to the wrong node, or a leader change just happened. |

Reads that return `UNAVAILABLE` increment `kv_unavailable_total` **and** (when
a ReadIndex confirmation failed) `raft_read_index_failures_total`. Writes that
never reach a majority increment `kv_unavailable_total` only.

### Raft consensus (`nexus-raft`)

| Name | Type | Emitted by | Meaning |
|---|---|---|---|
| `raft_elections_total` | counter | `RaftNode.startElection` | Elections started (a node entered candidacy). A steady trickle is normal after restarts; a sustained rise means flapping partitions, a down peer, or clock problems. |
| `raft_commits_total` | counter | `RaftNode.advanceCommit` | Log indexes committed, summed across advances (counts entries, not commit events). The throughput of committed entries: compare with `raft_log_flushes_total` to get entries per flush. |
| `raft_read_index_confirmations_total` | counter | `RaftNode.checkConfirmations` | ReadIndex confirmations that succeeded, so the read served its value. |
| `raft_read_index_failures_total` | counter | `RaftNode.checkConfirmations` | Confirmations that failed (step-down or timeout on the tick clock). A partitioned former leader shows up here, one per failed read. Rising together with `kv_unavailable_total` means reads are failing; reads are never served stale. |
| `raft_log_flushes_total` | counter | `RaftNode.flushLog` | `raft.log` forces (group commit). One per leader tick (or per 64 batched entries), and one per accepted AppendEntries on a follower. |
| `raft_log_unflushed_entries` | gauge | `RaftNode.propose`, `RaftNode.flushLog` | Leader log entries written but not yet forced. The one-batch lag group commit allows; returns to 0 every tick. A gauge that sticks above 0 means the leader is not ticking (or is wedged). |

## Reading a healthy cluster

- `raft_log_flushes_total` grows at most once per heartbeat-tick cadence on
  the leader (15 ms default) and roughly once per AppendEntries RPC on
  followers. Entries per flush is `raft_commits_total / raft_log_flushes_total`
  (leader; follower appends include replicated entries).
- `raft_log_unflushed_entries` is at or near 0, and sawtooths to 0 at least
  once per tick.
- `kv_unavailable_total` stays at 0. It is a cumulative counter; alert on its
  **rate**, not the raw value.
- `raft_elections_total` is flat except after restarts and genuine failover.
- `raft_read_index_confirmations_total` grows with read traffic and dominates
  `raft_read_index_failures_total` by orders of magnitude on a healthy
  cluster.

## Example Prometheus scrape and alerts

```yaml
scrape_configs:
  - job_name: nexusdb
    metrics_path: /metrics
    scrape_interval: 15s
    static_configs:
      - targets: ["127.0.0.1:9091", "127.0.0.1:9092", "127.0.0.1:9093"]
```

```promql
# Writes are failing (quorum loss or leadership churn).
rate(kv_unavailable_total[5m]) > 0

# A partitioned leader is failing ReadIndex confirmations.
rate(raft_read_index_failures_total[5m]) > 0

# Election churn.
rate(raft_elections_total[5m]) > 0.1

# Leader is not flushing its log.
raft_log_unflushed_entries > 0
```

These are examples, not measured-threshold guarantees: NexusDB publishes no
replicated-run latency SLO today (see
[benchmark-methodology.md](benchmark-methodology.md)), so tune to your own
baselines.

## What is not instrumented (yet)

- Request latency (no histograms; the benchmark numbers in
  [results/](results/) are the published latency source).
- Per-peer replication lag and snapshot sizes (snapshot bytes, log depth,
  `kv-dedup.log` size are planned gauges).
- Engine internals (buffer pool pin/evict counts, WAL bytes, B+ tree depth).

## See also

- [operational-runbook.md](operational-runbook.md) — how to start nodes, where
  the data lives, and what the files mean.
- [consistency-model.md](consistency-model.md) — why reads fail rather than
  return stale values, which is what makes `raft_read_index_failures_total`
  an alarm rather than a stat.
