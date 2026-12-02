# Failure model

Status: page checksums and the local log tail are implemented. Elections and partitions are specified and not implemented.

## In the model

- A process stops and later starts again with the files it had forced.
- The last write to a page or to the tail of a log may be torn. Checksums reject a torn page. A torn log tail is truncated.
- The network may drop, delay, duplicate, and reorder messages, and it may partition.
- A configured voter may be down. A Raft group accepts a new write when a majority of its configured voters are up and can communicate.
- Clocks move forward far enough for timeouts to fire. They are not synchronized, and correctness does not depend on their rate except that a very slow clock delays elections.

## Outside the model

- A node forging another node's messages. The network is trusted, and there is no authentication in the current design.
- A disk that returns success from `force` and then loses those bytes.
- A checksum that matches after silent corruption of a whole page, or any corruption that leaves the CRC valid.
- Byzantine replicas.
- Permanent loss of a majority of a group's disks. That group cannot be recovered from the remaining replica alone.

## Expected reactions

| Event | Reaction |
| --- | --- |
| Torn or checksum-mismatched allocated page | `open` throws `CorruptionException`. Implemented and tested |
| Process crash after `sync=always` | The crash double drops the page cache. Recovery returns the acknowledged mutation. Tested for the local engine |
| Process crash before force | The in-flight mutation is absent, including a grouped put that already returned and a split whose force fails. Tested |
| Corrupt log record before the tail | `open` throws `CorruptionException`. Tested |
| Leader process killed | A remaining majority elects a new leader. Acknowledged writes remain |
| Minority partition | That minority cannot commit. Clients of the old leader receive errors once the leader steps down. Leader-applied reads on the old leader may be stale until then |
| Stale leader | Documented under leader-applied reads. ReadIndex, when implemented, closes this window |
| Follower with a divergent log | Leader overwrites the conflicting suffix |

Power loss under `sync=grouped` may drop acknowledged mutations. That is specified, and tests for that mode must not claim otherwise.
