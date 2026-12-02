# Operational runbook

Status: a single-node process exists. Replication, metrics, and Terraform do not.

## Build

From the repository root, with JDK 21 or newer:

```text
mvnw.cmd verify
```

The first run downloads Maven 3.10.2 into the local Maven wrapper directory under the user home. Later runs reuse it.

## Start a single node

Default bind address is `127.0.0.1`. Default port is `50051`. The data directory holds `pages.db` and `wal.log`.

```text
java -cp nexus-server/target/nexus-server-0.1.0-SNAPSHOT.jar;nexus-server/target/dependency/* io.nexusdb.server.NexusServer data 127.0.0.1 50051
```

On macOS or Linux, use `:` between classpath entries. A simpler path for local work is to run the main from the IDE or:

```text
mvnw.cmd -pl nexus-server -am package
```

then put the module jar and its dependencies on the classpath. The process prints `NexusDB listening on 127.0.0.1:50051` when it is serving. There is no authentication.

## Client

```text
java -cp nexus-client/target/nexus-client-0.1.0-SNAPSHOT.jar;nexus-client/target/dependency/* io.nexusdb.client.Cli 127.0.0.1:50051 put hello world
java -cp nexus-client/target/nexus-client-0.1.0-SNAPSHOT.jar;nexus-client/target/dependency/* io.nexusdb.client.Cli 127.0.0.1:50051 get hello
```

Arguments are UTF-8 text. A value that starts with `0x` is hex. `cas` uses the tokens `absent` and `delete` for a null expected value and a delete update.

## What you cannot do yet

- Elect a leader or join a Raft group
- Take a logical snapshot for transfer
- Scrape Prometheus metrics
- Apply Terraform

## Credentials

No credential is required to build or to talk to the local server. When AWS or Grafana credentials appear, they stay in the environment or in an untracked file. They are not committed. `.gitignore` ignores `.env`, `*.pem`, and Terraform state files.

## Paid infrastructure

No AWS resource is created from this repository unless you explicitly approve an apply. The future Terraform phase is limited to `fmt` and `validate` until that approval.
