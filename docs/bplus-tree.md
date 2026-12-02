# B+ tree

Status: implemented in `io.nexusdb.storage.btree.BplusTree` and covered by `BplusTreeTest` and `BplusTreeProperties`. `compareAndSet` is implemented. A tree opened without a redo log does not recover a crash. `LocalEngine` journals mutations before it publishes them.

`BplusTree.open` takes a page store and a buffer pool and does not close either. A store whose root id is 0 receives one empty leaf, and that leaf stays the root of an empty tree. Later opens use the root already stored in the meta page.

## Order and cells

Keys sort in unsigned lexicographic order. A key whose first byte is `0xFF` sorts after a key whose first byte is `0x7F`. A shorter key that is a prefix sorts first. The maximum key is 256 bytes. The empty key is rejected. The maximum value is 1024 bytes. An empty value is a stored key. Putting an existing key replaces its value and leaves one cell.

The page header is unchanged. Slots grow up from byte 32 and payloads grow down from byte 4092. Each slot is the absolute page offset of a cell, as a little-endian `u16`. The free gap is written as zeros. See [ADR 0007](adr/0007-btree-cells.md).

A leaf cell is `u16` key length, `u16` value length, the key, and the value. One maximum cell is 1286 bytes including its slot, and two fit in the 4060-byte body. A fourth maximum cell does not. That is the split the page-format test checks.

An internal cell is `u16` key length, `u32` child page id, and the key bytes. The first cell has key length 0 and is the leftmost child. Each later key is the smallest key in that child. Leaves store a right sibling. `0` means there is no sibling. Internal pages leave the sibling field at 0. There are no parent pointers.

## Split, merge, underflow

A node splits when the new cell does not fit. The cut is the most even one that leaves both sides able to hold their cells. A leaf split copies the first key of the right leaf up as the parent separator. An internal split moves that separator up, so it is not stored in either resulting node. Splitting the root allocates a new internal root.

A node other than the root is underfull when the bytes used by its slots and cells are below half of the body, 2030 bytes. Delete then tries to redistribute with a sibling so both sides are at least half full. If that cut does not exist, it merges when the combined cells fit in one page. If they do not fit in one page, it redistributes at the most even cut that does fit. The root may stay under half. An internal root with one child is replaced by that child, and the old root page is freed.

## API

| Call | Behavior |
| --- | --- |
| `put(key, value)` | Insert or replace |
| `get(key)` | A copy of the value, or empty when the key is absent |
| `delete(key)` | `true` when a cell was removed |
| `scan(startInclusive, endExclusive, limit)` | Forward order. A null bound is open. `start` is included and `end` is excluded |
| `compareAndSet(key, expected, update)` | `expected` null means the key must be absent. `update` null deletes. A mismatch leaves the tree unchanged |

Each call takes a read lock or a write lock. Gets and scans share the read lock. Mutations hold the write lock for the whole call. Returned arrays are copies.

Reads go through the buffer pool, so a dirty frame is visible before it is flushed. `BufferPool.discard` drops a frame without writing it, and the tree calls that before `PageStore.free` so a stale frame is not flushed after the page is released. Closing the pool writes dirty pages. A later `PageStore.open` then sees those bytes.

## What a crash can lose

Opened with no redo log, `put` and `delete` publish pages through the pool and do not append a commit record. A process kill in the middle can leave a split half-applied. `LocalEngine` installs a redo log, forces it before publishing when `sync=always`, and recovers on the next `open`. That path is described in [wal-recovery.md](wal-recovery.md).

## Tests

- `0x7F` sorts before `0xFF`, a prefix sorts before the longer key, replace leaves one cell, and a scan includes the start and excludes the end.
- Four maximum-size cells split the root, and every key is still readable.
- Deletes after that kind of split collapse the tree back to one empty leaf, and a later put works.
- An empty tree, a one-key tree, and a tree that has split the root reopen after the pool is closed.
- `BplusTreeProperties` runs 25 random put/delete scripts against a `TreeMap` with the same unsigned order. Keys are arbitrary bytes, including values above `0x7F`. That run's edge-case count was 0. The signed-byte order and the maximum cell are unit tests.

## Manual review checklist

Unchecked. Tests exist. No person has been recorded as reviewing this code.

- [ ] Every key that was inserted and not deleted is reachable from the root.
- [ ] Leaf keys and internal separators are sorted in unsigned byte order.
- [ ] A split does not drop, duplicate, or reorder keys.
- [ ] The separator equals the smallest key in the right child.
- [ ] A merge does not drop keys, and the root is allowed to underflow.
- [ ] Replacing a key leaves one cell for that key.
- [ ] The scan includes `start` and excludes `end`.
- [ ] The empty tree, a one-key tree, and a tree that has split the root all reopen after a clean shutdown.
