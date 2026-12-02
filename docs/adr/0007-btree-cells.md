# ADR 0007 — B+ tree cells

Status: accepted and implemented in Phase 4. See [bplus-tree.md](../bplus-tree.md).

## Context

The page header is already frozen. The tree has to place keys and child pointers in the body without a second page size, and a leaf has to hold two maximum cells so a split is defined.

## Decision

- Keys are unsigned bytes, at most 256 long. The empty key is rejected. Values are at most 1024 bytes, and the empty value is stored.
- Slots grow upward from the body. Payloads grow downward. A slot is the absolute offset of its cell. The free gap is zeros.
- A leaf cell stores the key length, the value length, the key, and the value. Leaves keep a right-sibling page id.
- An internal cell stores the key length, the child page id, and the key. The first cell has a zero key length and is the leftmost child. Every later key is the smallest key in that child.
- A leaf split copies the right leaf's first key into the parent. An internal split moves the separator up.
- A non-root node below half of the body tries to redistribute, then merges, then redistributes at any cut that fits. The root may be under half. An internal root with one child is replaced by that child.
- The empty tree is one allocated root leaf.
- The tree reads and writes through the buffer pool. Gets and scans share a read lock. Mutations take the write lock for the whole call.

## Consequences

Two maximum leaf cells fit, and that is tested. A clean close followed by `open` returns the same cells, and that is tested. The write-ahead log stores one full leaf or internal image of this layout per changed page. A tree opened without that log is still not crash-atomic. Changing a cell field requires a new format version.
