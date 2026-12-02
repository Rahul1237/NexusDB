# Storage engine

Status: the page file, the buffer pool, the B+ tree, the write-ahead log, and the local engine are implemented and tested. The pool is described in [buffer-pool.md](buffer-pool.md). The tree is described in [bplus-tree.md](bplus-tree.md). Recovery is described in [wal-recovery.md](wal-recovery.md).

`PageStore` in `io.nexusdb.storage.page` owns `pages.db`. A returned mutation has been forced with `FileChannel.force(true)`, so a later `open` in a new process sees it. One `allocate` writes more than one page. Those writes are not crash-atomic. A crash before the commit record can leave a blank allocated page. `LocalEngine` redoes committed tree updates and does not undo that page.

## File

| File | Purpose |
| --- | --- |
| `pages.db` | Array of 4096-byte pages. In-place writes at `pageId * 4096` |
| `wal.log` | Not created yet |

The file name is fixed. The store creates it inside the directory it is given.

| Page | Contents |
| --- | --- |
| 0 | Meta page |
| 1 | The only allocation bitmap in format version 1 |
| 2 and above | `INTERNAL` or `LEAF` pages. Cell layout is in [bplus-tree.md](bplus-tree.md) |

Format version 1 is little-endian. The bitmap body holds `(4092 - 32) * 8 = 32480` page ids, from 0 through 32479. Page 0 and page 1 are allocated when the file is created. A full bitmap throws `NexusDbException` instead of growing a second bitmap page.

## Header

Every page uses the same 32-byte header. Bytes `[0, 4092)` are covered by a CRC32C stored at offset 4092. The checksum implementation is `java.util.zip.CRC32C`. `ChecksumsTest` checks the published Castagnoli value of the ASCII digits, `0xE3069283`.

| Offset | Width | Field |
| --- | --- | --- |
| 0 | u32 | page id |
| 4 | u64 | page log sequence number |
| 12 | u8 | type: `META=1`, `BITMAP=2`, `INTERNAL=3`, `LEAF=4` |
| 13 | u8 | flags |
| 14 | u16 | cell count |
| 16 | u16 | free-space start |
| 18 | u16 | free-space end |
| 20 | u32 | right sibling, `0` when there is none |
| 24 | 8 bytes | reserved, left zero by this version |
| 4092 | u32 | CRC32C of the preceding bytes |

`0` means "no sibling" and "no root". Page 0 is the meta page, so it is never a sibling or a root.

## Meta body

| Offset | Width | Field |
| --- | --- | --- |
| 32 | 4 bytes | magic `N`, `X`, `D`, `B` |
| 36 | u16 | format version `1` |
| 38 | u16 | page size `4096` |
| 40 | u32 | page count, the file length in pages |
| 44 | u32 | root page id, `0` when unset |
| 48 | u64 | checkpoint log sequence number |
| 56 | u8 | reserved, must be `0` |

`open` requires the file length to equal `pageCount * 4096`, the magic and version to match, and every allocated page to have a valid checksum and a header id equal to its slot. A checksum failure, a truncated file, an unknown type, a negative sibling, or a bitmap bit past the end of the file throws `CorruptionException`. The store does not repair the file.

Unallocated pages are not checksummed. `free` clears the bit and leaves the old bytes in place until a later `allocate` rewrites that id. The lowest free id is reused. Page 0, page 1, and the current root cannot be freed.

## API

`create`, `open`, `read`, `write`, `allocate`, `recoverAllocate`, `free`, `rootPageId`, `setRootPageId`, `checkpointLsn`, `setCheckpointLsn`, `force`, and `close`. `allocate` and `recoverAllocate` accept `LEAF` and `INTERNAL` only. `recoverAllocate` does nothing when the id is already allocated. `write` refuses the meta and bitmap pages. Public methods take one lock. A `Page` object itself is not safe to mutate from two threads.

## Local engine

`LocalEngine` in `io.nexusdb.storage.engine` creates the page file, the log, the buffer pool, and the tree. `put`, `get`, `delete`, `compareAndSet`, `scan`, `force`, `checkpoint`, and `close` are implemented. `compareAndSet` is also on `BplusTree` and works when no redo log is installed. Gets and scans share a read lock. Replication is not implemented.

## Manual review checklist

Unchecked. No person has been recorded as reviewing this implementation.

- [ ] Header offsets match the table above and the raw-byte test
- [ ] The checksum covers bytes `[0, 4092)` and uses CRC32C, and the digit check value is `0xE3069283`
- [ ] `open` rejects a torn allocated page, a short file, a bad version, and a bitmap bit past the end
- [ ] `open` accepts a freed page whose checksum is already wrong
- [ ] Free reuses the lowest id and the reused page body is zeros
- [ ] Page 0 and page 1 cannot be freed or overwritten through `write`
- [ ] A clean close followed by `open` returns the bytes that were written, including a `0xFF` payload and `Long.MIN_VALUE` log sequence numbers
- [ ] The class does not claim that `allocate` is crash-atomic
