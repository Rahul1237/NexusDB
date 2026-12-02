# Operational runbook

Status: single-node, replicated, sharded, and Compose clusters all run from
this repository. Metrics are documented in [metrics.md](metrics.md). The data
directory layout is in [architecture.md](architecture.md#on-disk-files).

## Build

From the repository root, with JDK 21 or newer:

```text
mvnw.cmd verify
```

The first run downloads Maven 3.10.2 into the local Maven wrapper directory
under the user home. Later runs reuse it. There is no coverage gate; JaCoCo
reports land in each module's `target/site/jacoco`.

## Start a single node

Default bind address is `127.0.0.1`. Default port is `50051`. The data
directory holds `pages.db` and `wal.log`.

```powershell
mvnw.cmd -pl :nexus-server -am package -DskipTests
mvnw.cmd -pl :nexus-server org.apache.maven.plugins:maven-dependency-plugin:3.11.0:copy-dependencies
java -cp "nexus-server\target\nexus-server-0.1.0-SNAPSHOT.jar;nexus-server\target\dependency\*" io.nexusdb.server.NexusServer data 127.0.0.1 50051
```

On macOS or Linux, use `:` between classpath entries. The process prints
`NexusDB listening on 127.0.0.1:50051` when it is serving.

## Start a replicated node

`ReplicatedServer` takes an existing data directory (it opens `pages.db`,
`raft.log`, `raft.state`, `raft.snapshot`, and `kv-dedup.log` when present)
or creates one. The peers are given as `id=host:port` pairs including the
node itself:

```powershell
java -cp "nexus-server\target\nexus-server-0.1.0-SNAPSHOT.jar;nexus-server\target\dependency\*" io.nexusdb.server.ReplicatedServer data-n1 1 127.0.0.1 5011 1=127.0.0.1:5011,2=127.0.0.1:5012,3=127.0.0.1:5013
```

One node per member, each with its own data directory. A node closed and
reopened on its own directory rejoins with its term, vote, log, and dedup
cursor — restart is just: stop the process, start it again with the same
arguments. Writes need a quorum; a minority leader rejects mutations with
`UNAVAILABLE` and does not serve stale reads.

## Start a sharded cluster

Each shard is an independent Raft group; the membership file lists one shard
per line (see [sharding.md](sharding.md)):

```text
shard 0: 127.0.0.1:5011 127.0.0.1:5012 127.0.0.1:5013
shard 1: 127.0.0.1:5111 127.0.0.1:5112 127.0.0.1:5113
```

Start each listed node as above; point a `ShardedClient` at the file.

## Metrics

Set `NEXUSDB_METRICS_PORT=<port>` in the environment (or call `startMetrics`)
and scrape `http://<host>:<port>/metrics`. The metrics port is separate HTTP;
clients still talk gRPC on the data port. Full series reference:
[metrics.md](metrics.md). The key ones: `kv_unavailable_total` (requests
rejected — quorum loss, leadership loss, failed read confirmations) and
`raft_read_index_failures_total` (a partitioned leader failing reads).

## Docker Compose cluster

`compose.yaml` describes a six-container local cluster (two shards of three).
`docker compose config` parses; the image build/boot was **not** verified on
the development machine (the Docker daemon never came up there), so treat
`docker compose up` as unverified until you run it.

## Terraform

`ops/terraform/` configures the same cluster on AWS. Terraform is not
installed on the development machine, so `terraform fmt`, `validate`, and
`apply` were never run there (the HCL parses with `python-hcl2` only).

## Client

```powershell
java -cp "nexus-client\target\nexus-client-0.1.0-SNAPSHOT.jar;nexus-client\target\dependency\*" io.nexusdb.client.Cli 127.0.0.1:50051 put hello world
java -cp "nexus-client\target\nexus-client-0.1.0-SNAPSHOT.jar;nexus-client\target\dependency\*" io.nexusdb.client.Cli 127.0.0.1:50051 get hello
```

Arguments are UTF-8 text. A value that starts with `0x` is hex. `cas` uses the
tokens `absent` and `delete` for a null expected value and a delete update.

## Recovery and failure behavior

- **Storage (`wal.log` + `pages.db`)**: a torn tail or uncommitted suffix is
  truncated; a bad checksum with a valid record after it refuses startup.
  See [wal-recovery.md](wal-recovery.md).
- **Raft (`raft.log`, `raft.state`, `raft.snapshot`)**: a torn trailing record
  is truncated; a corrupt record with a valid successor refuses startup.
  The dedup journal (`kv-dedup.log`) replays the apply cursor and dedup
  window; one command may re-execute after a crash in the microscopic
  engine-durable/journal-not window (see
  [replicated-kv.md](replicated-kv.md)).
- Corrupted `pages.db` (bad checksum on an allocated page) refuses startup.
  Do not hand-edit the files.

## Credentials

No credential is required to build or to talk to a local server. When AWS or
Grafana credentials appear, they stay in the environment or in an untracked
file. They are not committed. `.gitignore` ignores `.env`, `*.pem`, and
Terraform state files.

## Paid infrastructure

No AWS resource is created from this repository unless you explicitly approve
an apply.
