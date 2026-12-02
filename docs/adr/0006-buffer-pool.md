# ADR 0006 — Buffer pool eviction

Status: accepted and implemented in Phase 3. See [buffer-pool.md](../buffer-pool.md).

## Context

The page file is correct, and every tree operation will be slow if it reads from disk. The cache has to keep a fixed number of pages, refuse to drop a page a caller is using, and give the later write-ahead log a function to run before a dirty page is written.

## Decision

- The default capacity is 256 frames. The constructor rejects a capacity below 1. The table never holds more frames than that.
- Eviction is least-recently-used among frames whose pin count is zero. A hit moves an unpinned frame to the newest position.
- A miss reads the page before it evicts. A failed read leaves the other frames alone.
- A dirty eviction calls `DirtyPageFlusher.beforeWrite` with the live page, then `PageStore.write`. Either throw leaves the frame resident and dirty.
- The flusher must not call the pool. The pool throws `IllegalStateException` if it does.
- `markDirty` rejects page 0 and page 1. A clean copy of those pages can be evicted.
- `close` writes dirty frames even while they are pinned and does not close the store.
- The pool lock is taken before the page-store lock and is held across the disk read and the dirty write.

## Consequences

Pinned pages survive a full pool, and that is tested. A crash can still lose a dirty page that has not been evicted, because there is no log. `PageStore.write` forces the file, so today's dirty eviction is a force. The no-force rule in [ADR 0002](adr/0002-redo-only-recovery.md) starts when the log owns the flusher. Callers must not use a `Page` after unpin. Two threads that both hold a pin can both write the same bytes; the tree lock is the later guard for that.
