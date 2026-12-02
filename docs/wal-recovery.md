# Write-ahead log and recovery

Status: implemented for the local engine in `io.nexusdb.storage.wal` and `io.nexusdb.storage.engine`. Covered by `LocalEngineTest` and `WalTest`. See [ADR 0002](adr/0002-redo-only-recovery.md). The checklist below is unchecked.

## Files

A data directory holds `pages.db` and `wal.log`. `LocalEngine.open` requires the log. It does not skip recovery when the file is missing.

`wal.log` starts with 8 bytes: ASCII `NXWAL`, a version byte `1`, and two zero bytes. A page log sequence number of 0 means that page has no redo, so the first record is stored at offset 8 and a real record offset is never 0. A header that does not match refuses open.

## Record

Little-endian. The log sequence number is the file offset of the record, and the record stores that same value.

| Offset | Field |
| --- | --- |
| 0 | `u32` record length, including this header and the checksum. Minimum 24 |
| 4 | `u16` type |
| 6 | `u16` reserved, written as 0 |
| 8 | `u32` page id |
| 12 | `u64` log sequence number |
| 20 | payload |
| end − 4 | `u32` CRC32C of every preceding byte in the record |

| Type | Code | Payload |
| --- | --- | --- |
| Allocation | 1 | one byte, the page type code |
| Free | 2 | empty |
| Leaf image | 3 | `u32` right sibling, `u16` cell count, then each cell as `u16` key length, `u16` value length, key, value |
| Internal image | 4 | `u16` entry count, then each entry as `u16` key length, `u32` child, and the key when the length is not 0. Length 0 is the leftmost child |
| New root | 5 | empty. The page id is the new root |
| Commit | 6 | empty |
| Checkpoint | 7 | empty |

A tree mutation logs one full after-image of each changed page, not a separate record per cell. Redo replaces the cell set and the sibling. Applying the same image twice does not add a second copy of a cell. The image is the frozen form of a cell insert, update, or delete for format version 1.

Order inside one commit: allocation records for pages this operation allocated, page images, a new-root record when the root id changes, free records, then commit. `PageStore.allocate` has already forced the new page and the bitmap before the commit record exists. A crash before commit can leave that page allocated and blank. The id is not reused. There is no undo. That leak is accepted.

## Force points

Records sit in a process buffer until `force`. `force` writes them and calls `FileChannel.force(true)`. `crashForTest` drops the buffer and drops cached pages without writing them. This is the crash double used by the tests. A real operating system can write a buffer before `force`. The double does not model that, and it does not model a disk that returns from `force` and then loses the bytes.

| Mode | When the call returns | What the crash double can drop |
| --- | --- | --- |
| `sync=always` (default) | After `force` on the log | Nothing this call appended. The pages may still be only in the cache |
| `sync=grouped` | After the records are in the process buffer | That put, including one that already returned |

`sync=grouped` has no timer thread. `force`, `checkpoint`, and `close` write the buffer. A grouped put that returns can be absent after `crashForTest`. That mode is not power-fail durable. A full buffer pool refuses to evict a page whose commit is not yet inside the forced prefix, so a later grouped put can throw while those pages are still dirty.

`sync=always` does not flush `pages.db` before it returns. The engine flusher writes a dirty page only when its page log sequence number is greater than 0 and at or below the last commit record inside the forced prefix. It then forces the log if that record is not yet inside the forced file length. `PageStore.write` still forces `pages.db` when a write is allowed. A buffer pool constructed with another flusher, including the pool tests, does not apply this rule.

## Recovery

`LocalEngine.open` recovers before it creates the buffer pool.

1. Read the checkpoint log sequence number from the meta page. Zero means "start after the header". Any other value must be the offset of a checkpoint record.
2. Scan from that offset.
3. A record whose length runs past the end of the file, or a bad checksum or log-sequence mismatch with no valid record after it, is a torn tail. Truncate back to the end of the previous commit or checkpoint.
4. A bad checksum or log-sequence mismatch that is followed by a later valid record throws `CorruptionException`. Open does not truncate that file.
5. A complete suffix with no commit is truncated.
6. Redo committed allocation, page-image, new-root, and free records whose log sequence number is newer than the page. A page image is skipped when `page.pageLsn()` is already at least the record's log sequence number. Allocation of an id that is already allocated does not rewrite the page.

A checkpoint forces the log, flushes dirty pages, appends a checkpoint record, forces that record, and stores its offset in the meta page. Recovery of a later put starts at that record. The earlier put is already on the page.

## What the tests did

`LocalEngineTest` and `WalTest`, in the `mvn verify` recorded in [ai-development-log.md](ai-development-log.md):

- After `sync=always` put and `crashForTest`, the root leaf on disk still has cell count 0. The next `open` returns the value.
- A crash on the force of a fourth maximum cell leaves the first three cells and a leaf root. Three maximum cells fit in one leaf. The fourth splits.
- Four maximum cells that commit, then a crash before any page flush, leave an internal root whose on-disk cell count is 0. Recovery returns all four.
- Truncating the last byte of the log keeps the preceding commit and drops the uncommitted suffix.
- Flipping the byte at file offset 22, inside the first record and before its checksum, with a valid record after it, makes `open` throw `CorruptionException`.
- An empty value comes back as a present empty array. A missing key is an empty `Optional`.
- Close, open, and open again leave one cell.
- A grouped put without `force` is absent after `crashForTest`. The same put after `force` is present, and the leaf cell count on disk was still 0 before recovery.
- A checkpoint, then another put, then a crash, returns both keys. The stored checkpoint log sequence number is greater than 0.
- `compareAndSet` updates only when the observed value matches. `null` expected means absent. `null` update deletes. An empty expected matches an empty value. The result is still there after a crash.
- Two commit records have log sequence numbers equal to their file offsets, and the second is greater.

`BplusTreeTest` also covers `compareAndSet` with no redo log. A tree opened that way still does not recover a crash.

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing this code.

- [ ] A page image is never written while its log sequence number is above the last committed, forced log sequence number
- [ ] Redo of a record whose log sequence number is already on the page does not duplicate the cell
- [ ] A torn final record is ignored, and the preceding commit is kept
- [ ] A checksum failure in the middle of the log refuses startup
- [ ] A crash during a split either keeps the pre-split tree or finishes the committed split
- [ ] Log sequence numbers increase with file order
- [ ] Empty values survive recovery and remain distinct from a missing key
- [ ] `sync=grouped` tests do not assert power-fail durability
