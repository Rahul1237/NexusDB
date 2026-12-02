# Sharding

Status: implemented. Two shards × three Raft members run in tests
([ShardedClusterTest](../integration-tests/src/test/java/io/nexusdb/it/ShardedClusterTest.java));
a six-container local cluster is described in
[compose.yaml](../compose.yaml).

## Design

NexusDB shards by key. Every shard is a fully independent Raft group
running its own `ReplicatedServer` cluster. There is no cross-shard
transactions, no rebalancing, and no replication between shards. A
write to shard A commits if A has quorum, regardless of shard B. The
consistency contract of one shard (quorum writes, leader-applied
reads, idempotency) is unchanged; see
[replicated-kv.md](replicated-kv.md).

Routing is client-side: `ShardedClient`
([nexus-client](../nexus-client)) owns the shard map and picks the
shard for a key, so the server stays single-shard. A server-side
proxy alternative was rejected: `ShardedClient` already dedups
mutating requests by `(clientId, requestId)`, so a wrong route fails
fast with the correct leader hint and retries at the right place.

## Hashing

Keys are hashed with 64-bit FNV-1a plus the Murmur3 `fmix64`
finalizer ([Fnv1a](../nexus-common/src/main/java/io/nexusdb/common/shard/Fnv1a.java)).
The finalizer matters: raw FNV-1a clustered sequentially-numbered
keys badly enough that one shard of a 4-shard ring took 2040 of
10,000 keys instead of 1250. Hash values are interpreted unsigned.

## Consistent hash ring

`HashRing` ([nexus-common](../nexus-common/src/main/java/io/nexusdb/common/shard/HashRing.java))
places 128 virtual nodes per shard (the default) on the ring; `shardOf`
returns the owner of the first ring point at or after the key's hash,
wrapping around. The ring is built from the shard count only, so all
`ShardedClient`s with the same shard count agree on ownership.

`ShardConfig`
([nexus-common](../nexus-common/src/main/java/io/nexusdb/common/shard/ShardConfig.java))
is the membership file:

```text
# shard 0: 127.0.0.1:5011 127.0.0.1:5012 127.0.0.1:5013
shard 0: 127.0.0.1:5011 127.0.0.1:5012 127.0.0.1:5013
shard 1: 127.0.0.1:5111 127.0.0.1:5112 127.0.0.1:5113
```

Each line is one shard and its Raft members. The ring index is the
position of the line in the file; `shardOf` returns the shard **id**
from the line, so ids do not have to be `0..n-1`. IPv6 hosts are not
supported in this format.

## Client routing

`ShardedClient`:

- holds a stable random UUID `clientId` and one atomic `requestId`
  sequence, shared across all shard connections, so retried writes
  carry the same id and the server dedups them (see
  [replicated-kv.md](replicated-kv.md#idempotency));
- connects lazily to each shard's members and retries a write up to
  `MAX_REDIRECTS=8` times on `FAILED_PRECONDITION` by reconnecting to
  the leader named in the not-leader hint (parsed by
  `NexusClient.leaderHintOf`);
- no longer routes after 8 redirects (returns the last error) and
  does not retry `UNAVAILABLE` — a quorum loss surfaces as an error,
  not a hot loop;
- `scan(start, end, limit)` fans out to **every** shard, merge-sorts
  the results in unsigned key order (`java.util.Arrays.compareUnsigned`,
  the same order the B+ tree uses), and truncates. Cross-shard scan
  limits are approximate: a key range beyond the first
  `limit` entries of a shard is not returned even if it would belong
  in the merged window.

## Independent quorums (the point of the design)

Losing a shard's quorum must not affect the other shard. The
integration test kills the shard-0 leader plus a follower (2 of 3 →
no quorum) and asserts: a `put` to a shard-0 key fails with
`UNAVAILABLE`, while puts and gets on shard-1 keys still succeed.

## Limitations (deliberate, not drops)

- No key migration or rebalancing; shard membership is fixed by the
  config file, and growing the ring reshuffles ownership (consistent
  hashing usually moves a minority of keys, but no data moves
  automatically).
- The ring position is the config line order, so editing the config
  (reordering lines) changes ownership even with the same members.
- No cross-shard transactions and no cross-shard atomicity of
  multi-key writes with a single `ShardedClient` call.
- Single-port per node (gRPC + Raft on 50051; metrics on a separate
  port), same as the replicated server.

## What I still owe before calling this done

- [ ] Rebalancing / range-aware or key-range sharding when a shard's
  data size outgrows its peers (measured, not guessed).
- [ ] Membership changes while the cluster is running (today the
  server takes peers once at startup).
- [ ] A measured multi-shard throughput/latency run published in
  [results/](results/) (the current numbers are single-node local).
