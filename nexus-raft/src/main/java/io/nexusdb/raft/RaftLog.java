package io.nexusdb.raft;

import java.util.List;

/**
 * Durable Raft log. Indexes start at 1. The empty log has last index 0 and last term 0.
 *
 * <p>The party that <em>acknowledges</em> an entry owns its durability:
 * {@link #append} appends and forces. The leader may instead {@link
 * #appendBatched} and defer the force to {@link #flush}, because Raft needs
 * the entry on a majority, not necessarily on the leader itself — the
 * leader's own copy can lag behind its commit index by a batch (bounded by
 * the caller's cap/heartbeat cadence) without breaking Leader Completeness.
 */
public interface RaftLog {

    long lastIndex();

    long termAt(long index);

    LogEntry entryAt(long index);

    List<LogEntry> entriesFrom(long indexInclusive);

    void append(LogEntry entry);

    /**
     * Appends every entry, in order, without forcing. A single {@link #flush}
     * after this call makes the whole batch durable.
     */
    void appendBatched(List<LogEntry> entries);

    /** Makes every entry appended so far durable (a no-op for in-memory logs). */
    void flush();

    void truncateFrom(long indexInclusive);

    /**
     * Drops all entries at and below {@code indexInclusive}. The local
     * snapshot (index/term/bytes) must be persisted separately. Implementations
     * must survive a crash of the process or of the machine otherwise the
     * semantics of this call are meaningless.
     */
    void compactThrough(long indexInclusive);

    default long lastTerm() {
        long last = lastIndex();
        return last == 0 ? 0 : termAt(last);
    }
}
