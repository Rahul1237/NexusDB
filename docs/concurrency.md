# Concurrency

Status: implemented. `BplusTree` and `LocalEngine` each use a `ReentrantReadWriteLock`. Covered by `BplusTreeConcurrencyTest` and `LocalEngineConcurrencyTest`. The checklist below is unchecked.

## Design

A single `ReentrantReadWriteLock` on the tree guards page bytes and the published root.

- Any number of gets or scans may hold the read lock.
- A put, delete, or compare-and-set holds the write lock for the whole operation, including the log append and the publish into the buffer pool.
- A scan holds the read lock until the list is returned, so it does not observe a commit that happens mid-scan. Writers wait for that scan.
- `compareAndSet` takes the write lock first. A read lock cannot be upgraded, so the call must not start with a shared get.
- Validation that rejects a key runs before the write lock is taken, so a bad key does not leave the lock held.

`LocalEngine` has its own `ReentrantReadWriteLock` with the same read and write split. Gets and scans share the engine read lock. Mutations, `force`, `checkpoint`, `crashForTest`, and `close` take the engine write lock. The engine lock is taken around the tree call. The journal still runs under the tree write lock before pages are pinned. The flusher, while holding the pool lock, may force the log. It does not reenter the pool.

The buffer pool takes its lock before the page-store lock and holds it across the disk read and a dirty write.

One writer at a time removes lock-order cycles inside the tree. There is no deadlock detector. Latch coupling is not scheduled.

## What a concurrent caller can observe

A get returns a value from a committed operation. It does not return a mixture of two versions of the same cell. Two writers of the same key are ordered by the write lock; the later commit is the value a following get observes. Writers of distinct keys all complete, and a later single-threaded read sees every key.

Compare-and-set is the atomic read-modify-write. Lost updates are defined against that operation, not against a blind put.

## Tests

- Two readers hold the tree lock at once, and a writer cannot take the write lock until they release it. The same check runs on the engine.
- Concurrent writers of distinct keys and concurrent readers see only whole values. A scan returns every key in unsigned order.
- An oversized key throws before the write lock is taken, and another thread can acquire that lock immediately.

## Manual review checklist

Unchecked. Tests have been run. No person has been recorded as reviewing this file.

- [ ] A reader never observes a cell whose key bytes and value bytes come from different commits
- [ ] A pinned page cannot be evicted by another thread
- [ ] The write lock is held across the commit record and the in-memory publish
- [ ] Read-lock holders do not block each other
- [ ] An operation that fails validation (oversized key) does not leave the write lock held
