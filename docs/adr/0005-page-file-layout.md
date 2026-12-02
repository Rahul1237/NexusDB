# ADR 0005 — Page file layout

Status: accepted and implemented in Phase 2. See [storage-engine.md](../storage-engine.md) for the offset table.

## Context

The page store has to freeze a layout before the buffer pool and the B+ tree store cells in it. Format version 1 also has to detect a torn page without a write-ahead log.

## Decision

- Pages are 4096 bytes. The header is 32 bytes. The last four bytes are the CRC32C of the bytes before them.
- The checksum is `java.util.zip.CRC32C`. A hand-rolled polynomial is not used. The known check value for the ASCII digits is tested.
- One bitmap page covers 32480 page ids. The file does not grow a second bitmap in this version.
- `0` is the sentinel for "no root" and "no right sibling".
- `open` checks every allocated page and refuses the file on mismatch. It does not truncate, rebuild, or skip a bad page.
- Each public mutation forces the file before it returns. `allocate` still updates the new page, the meta page, and the bitmap as separate writes. That sequence is not crash-atomic.

## Consequences

A clean reopen is tested. A crash in the middle of `allocate` can make the next `open` throw `CorruptionException` until the write-ahead log exists. Callers must not describe the page store as durable across process kill.

The B+ tree phase uses this header. Changing an offset requires a new format version.
