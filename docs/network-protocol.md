# Network protocol

Status: the `NexusKv` and `Raft` services are implemented. Both are served by
`ReplicatedServer` on one port; `NexusServer` serves `NexusKv` alone.

## Transport

Client RPCs use gRPC on `grpc-netty-shaded`. Protobuf definitions live in `nexus-rpc/src/main/proto`. The protoc version is 3.25.9, locked with [ADR 0004](adr/0004-dependency-versions.md). Generated stubs are in `io.nexusdb.rpc.v1`.

## Client service

`NexusKv` exposes unary `Put`, `Get`, `Delete`, `CompareAndSet`, and `Scan`. Scan returns one response with up to `limit` entries.

| Condition | Status |
| --- | --- |
| Missing key on get | OK, `found=false` |
| Delete of a missing key | OK, `removed=false` |
| Empty key, or key/value over the format limit | `INVALID_ARGUMENT` |
| Message larger than 4 MiB | Rejected by the gRPC size limit |

`CompareAndSet` uses `has_expected` and `has_update` flags so an empty value is distinct from "absent" and from "delete".

The default bind address is `127.0.0.1`. The max inbound message size is 4 MiB. There is no authentication. The server does not proxy to another node. In replicated mode a follower answers `FAILED_PRECONDITION` with a leader hint, and a mutation without quorum answers `UNAVAILABLE`.

## Raft service

`nexus_raft.proto` defines unary `RequestVote`, `AppendEntries`, and `InstallSnapshot`. They are served on the same port as `NexusKv` by `ReplicatedServer`. The request has no `to` field: the receiver answers the sender it got the request from. See [replicated-kv.md](replicated-kv.md).

## Process entry points

- `io.nexusdb.server.NexusServer` — `java ... NexusServer [dataDir] [host] [port]`. Default host `127.0.0.1`, default port `50051`.
- `io.nexusdb.server.ReplicatedServer` — `java ... ReplicatedServer <dataDir> <selfId> <host> <port> <id=host:port,...>`. Fresh data directory only.
- `io.nexusdb.client.Cli` — `java ... Cli host:port put|get|delete|cas|scan ...`

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing this code.

- [ ] The server binds to `127.0.0.1` by default
- [ ] An oversized key returns `INVALID_ARGUMENT`
- [ ] A missing get returns `found=false`
- [ ] A forced put survives a server reopen
- [ ] A replicated follower names the leader in its `FAILED_PRECONDITION` description
- [ ] A minority leader returns `UNAVAILABLE` for a mutation
