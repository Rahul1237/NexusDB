# ADR 0002 — Redo-only crash recovery

Status: accepted and implemented for the local engine. The operational description is [wal-recovery.md](../wal-recovery.md). The checklist below is unchecked, and no person has been recorded as reviewing the code.

## Context

A single-key B+ tree update can dirty several pages when a leaf splits. Full ARIES undo, compensation records, and fuzzy checkpoints are a large separate project. The portfolio still needs a crash behavior that can be stated exactly and tested with a file double.

## Decision

Format version 1 uses redo-only recovery:

- One mutating operation runs at a time. This matches the single tree write lock.
- Redo records are physiological and name the page they modify. A commit record closes the operation.
- Pages touched by an uncommitted operation are not flushed. The flusher writes a dirty page only when `pageLsn` is at or below the last committed log sequence number, and only after the WAL has been forced through that number.
- On open, a torn last record or an uncommitted suffix is truncated. Committed records with `record.lsn > page.pageLsn` are redone.
- A checksum failure before the truncatable tail refuses startup.
- Checkpoints are sharp: take the write lock, force dirty pages, append a checkpoint record.
- The log sequence number is the file offset of the record.
- `sync=always` is the default and forces before an acknowledged mutation returns. `sync=grouped` is a documented weaker mode.

Aborted in-memory work restores the page copies taken at the start of the operation. Because writers are serial, an uncommitted suffix is always a suffix.

## Consequences

There is no undo log and no multi-key transaction. A crash before the commit record can leave a blank allocated page; the id is not reused. Latch coupling, if it is ever added, has to preserve the no-steal rule or this ADR is replaced. Grouped sync has no timer thread and must not be described as power-fail durable. The implementation forces the log before a checkpoint flushes pages, so a grouped commit is durable before those pages are written.

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing the implementation.

- [ ] A page image is never written while its log sequence number is above the last committed, forced log sequence number.
- [ ] Redo of a record whose log sequence number is already on the page does not duplicate the cell.
- [ ] A torn final record is ignored, and the preceding commit is kept.
- [ ] A checksum failure in the middle of the log refuses startup.
- [ ] A crash during a split either keeps the pre-split tree or finishes the committed split.
- [ ] Log sequence numbers increase with file order.
- [ ] Empty values survive recovery and remain distinct from a missing key.
- [ ] `sync=grouped` tests do not assert power-fail durability.
