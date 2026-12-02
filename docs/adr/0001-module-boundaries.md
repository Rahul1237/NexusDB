# ADR 0001 — Module boundaries

Status: accepted (Phase 1)

## Context

A storage engine's page layout, buffer pool, B+ tree, and write-ahead log share one rule: a dirty page is written only after its redo record is committed and forced. Raft must be testable without opening that engine.

## Decision

The reactor has seven modules:

| Module | May depend on |
| --- | --- |
| `nexus-common` | nothing |
| `nexus-storage` | common |
| `nexus-raft` | common |
| `nexus-rpc` | nothing in Phase 1; gRPC and Protobuf when protos arrive |
| `nexus-server` | storage, raft, rpc |
| `nexus-client` | rpc |
| `integration-tests` | client, server |

The buffer pool, B+ tree, WAL, latches, and local engine are packages inside `nexus-storage`. The CLI is a main class inside `nexus-client`. Metrics live in `nexus-server`. The benchmark module is added later behind a profile.

`nexus-raft` has no dependency on `nexus-storage`.

## Consequences

A change to the page header can be made in one module. Consensus tests do not boot a buffer pool. The server is the composition root and is the module allowed to wire a committed entry to the engine.

Adding a Maven module requires a new ADR.
