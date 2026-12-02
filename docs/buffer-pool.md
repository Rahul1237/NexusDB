# Buffer pool

Status: implemented in `io.nexusdb.storage.buffer` and covered by `BufferPoolTest` and `BufferPoolProperties`. It does not store keys, and it is not a substitute for the write-ahead log.

`BufferPool` caches pages from a `PageStore` it does not close. The default capacity is 256 frames, which is 1 MiB of 4096-byte pages. A smaller capacity is a hard limit, not a target. Frames are created when a page is first pinned, up to that limit.

## Behavior

- `pin` returns the resident `Page`. A hit increments the pin count. A miss reads the page, evicts if the table is full, then inserts the page with pin count 1.
- The read happens before eviction. A failed read does not drop another frame.
- `unpin` decrements the pin count. Unpinning a page whose count is already zero throws `IllegalArgumentException`.
- `markDirty` requires a positive pin count. Page 0 and page 1 are rejected, because `PageStore.write` refuses them. A clean meta page can still be pinned and evicted.
- Eviction chooses the least recently used frame whose pin count is zero. A hit on an unpinned page moves that frame to the newest end. Extra pins do not put the frame on the list. The last unpin does.
- If every frame is pinned, `pin` of a missing page throws `PoolExhaustedException`.
- A dirty victim calls `DirtyPageFlusher.beforeWrite` with the live page, then `PageStore.write`. The flusher sees `page.pageLsn()` at eviction time. A throw from the flusher or the write leaves the frame resident and dirty, and the replacement page is not installed.
- The flusher must not call the pool. Reentry throws `IllegalStateException` and the victim stays dirty.
- `close` writes every dirty frame, including one that is still pinned, then rejects later calls. A second close returns. A flush failure leaves the pool open. The store stays open either way.
- `discard` drops an unpinned frame and does not write it. A missing page is ignored. The tree calls it before freeing a page.
- Two threads pinning the same missing page share one frame. The pool lock makes the insert atomic.

The replacement structure is a map from page id to frame plus a doubly linked list of unpinned frames. A hit and an eviction are both constant time. Clock replacement is a later change if a profile says the list matters.

## Locking

The pool lock covers the frame table, the pin counts, and the dirty bits. It is held across `PageStore.read` and across a dirty `PageStore.write`. The page-store lock is taken second. The bytes inside a returned `Page` are not guarded by the pool lock. The B+ tree and the local engine each use a read/write lock. See [concurrency.md](concurrency.md).

`PageStore.write` forces the file before it returns. Every dirty eviction and every `close` of a dirty pool therefore forces `pages.db`. The local engine's flusher refuses that write when the page has no redo or its log sequence number is above the last commit inside the forced prefix. A pool given another flusher, including the pool tests, writes a dirty frame as soon as it is evicted or the pool is closed. See [wal-recovery.md](wal-recovery.md).

## What this does not guarantee

A dirty page that the engine has not flushed is still described by its redo record. Process kill drops the frame. `LocalEngine.open` redoes a committed record. A pool with no log has nothing to redo. The pool does not checksum on the way in; `PageStore.read` already rejected a bad page. The pool does not repair a page.

## Tests

- A pinned page stays resident when the pool is full and another page is pinned.
- Touch order matches an LRU list, including a hit that moves a frame to newest. `BufferPoolProperties` checks the same rule for 40 random scripts of pin, unpin, and mark-dirty on four pages in a pool of two.
- A dirty eviction invokes the flusher before the frame is reused, and the flusher observes the log sequence number set after `markDirty`.
- A failed flush leaves the old disk bytes in place.
- A clean meta page is evicted without calling the flusher.
- `close` writes a page that is still pinned and does not close the store.
- `discard` drops a dirty unpinned frame, and the page file keeps the previous bytes.

## Manual review checklist

Unchecked. Tests exist. No person has been recorded as reviewing this code.

- [ ] Pin count never goes negative.
- [ ] A frame with a positive pin count is absent from the eviction candidate list.
- [ ] Dirty bytes are not discarded without a successful flush.
- [ ] Two threads pinning the same missing page create one frame.
- [ ] Pool capacity is the configured frame count, not a soft hint.
