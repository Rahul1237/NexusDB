# Benchmark methodology

Status: implemented. `nexus-benchmark` exists (JMH micro-benchmarks plus a
YCSB-style `WorkloadRunner`); the first published run is
[results/2026-12-01-local-run.md](results/2026-12-01-local-run.md).

Numbers in [results/](results/) are measurements. A target in a design note is not a measurement. This file is the template a run has to fill in.

## What a published run records

- Date and git commit
- CPU model, core count, RAM, disk type, operating system
- JVM vendor, version, and heap flags
- Dataset size, value size, key pattern, and distribution (uniform or Zipfian)
- Thread count
- Warmup iterations and duration
- Measurement duration
- Durability mode (`sync=always` or `sync=grouped`) and whether the run is local or replicated
- Buffer pool size in pages
- Operations per second
- Latency p50, p95, and p99
- Cache hit rate, WAL force time, bytes written, and process RSS when the run collected them

## Workloads

The runner will implement three YCSB-style mixes against the single-key API:

| Name | Mix |
| --- | --- |
| A | 50% read, 50% update |
| B | 95% read, 5% update |
| C | 100% read |

The runner lives in this repository. A result from it is labeled YCSB-style. It is not an official YCSB certification.

JMH covers in-process local gets and puts, including a dataset that fits in the buffer pool and one that does not.

## Where runs happen

GitHub-hosted runners are not used as a performance oracle. CI may compile the benchmark module. The command output and the table of numbers are copied into `docs/results/` from the machine named in the record.

## How to run

```powershell
.\mvnw.cmd -B -q -pl :nexus-benchmark -am package -DskipTests
.\mvnw.cmd -B -q -pl :nexus-benchmark org.apache.maven.plugins:maven-dependency-plugin:3.11.0:copy-dependencies
java -cp "nexus-benchmark\target\classes;nexus-benchmark\target\dependency\*" org.openjdk.jmh.Main io.nexusdb.benchmark.LocalGetBenchmarks io.nexusdb.benchmark.ColdCacheBenchmarks -wi 2 -i 3 -f 1 -r 2s
java -cp "nexus-benchmark\target\classes;nexus-benchmark\target\dependency\*" io.nexusdb.benchmark.WorkloadRunner A 100000 100 4 10 42 3
```

The third argument group is `records valueBytes threads seconds [seed] [warmupSeconds]`; `WorkloadRunner` workloads: `A` (50/50), `B` (95/5), `C` (100% read). Durability is fixed to `Sync.ALWAYS` for workload runs and the hot JMH benchmarks (see above for why `GROUPED` is not used there), which the record states.

## Replication measurements

When a replicated run is published it also records replication lag, the time from leader loss to a new leader that can acknowledge a write, and the time to reopen a node from its log. Those figures come from the same machine description. They are omitted until the run exists.
