package io.nexusdb.raft;

import java.util.ArrayList;
import java.util.List;

/**
 * In-memory Raft log. Indexes are absolute. After a snapshot through index {@code N},
 * {@link #compactThrough(long)} drops those entries and {@link #lastIndex()} becomes {@code N}
 * when the suffix is empty.
 */
public final class InMemoryRaftLog implements RaftLog {

    private long firstIndex = 1;
    private final List<LogEntry> entries = new ArrayList<>();

    @Override
    public long lastIndex() {
        if (entries.isEmpty()) {
            return firstIndex - 1;
        }
        return firstIndex + entries.size() - 1;
    }

    @Override
    public long termAt(long index) {
        return entryAt(index).term();
    }

    @Override
    public LogEntry entryAt(long index) {
        int offset = offsetOf(index);
        return entries.get(offset);
    }

    @Override
    public List<LogEntry> entriesFrom(long indexInclusive) {
        if (indexInclusive > lastIndex() + 1) {
            throw new IllegalArgumentException("index past the end of the log");
        }
        if (indexInclusive < firstIndex) {
            throw new IllegalArgumentException("index " + indexInclusive + " was compacted");
        }
        if (indexInclusive == lastIndex() + 1) {
            return List.of();
        }
        return List.copyOf(entries.subList(offsetOf(indexInclusive), entries.size()));
    }

    @Override
    public void append(LogEntry entry) {
        entries.add(entry);
    }

    @Override
    public void appendBatched(List<LogEntry> batch) {
        entries.addAll(batch);
    }

    @Override
    public void flush() {
        // Nothing to force: the log is the memory.
    }

    @Override
    public void truncateFrom(long indexInclusive) {
        if (indexInclusive < firstIndex) {
            entries.clear();
            return;
        }
        if (indexInclusive <= lastIndex()) {
            entries.subList(offsetOf(indexInclusive), entries.size()).clear();
        }
    }

    @Override
    public void compactThrough(long indexInclusive) {
        if (indexInclusive < firstIndex - 1) {
            return;
        }
        if (indexInclusive >= lastIndex()) {
            entries.clear();
            firstIndex = indexInclusive + 1;
            return;
        }
        entries.subList(0, offsetOf(indexInclusive) + 1).clear();
        firstIndex = indexInclusive + 1;
    }

    public long firstIndex() {
        return firstIndex;
    }

    private int offsetOf(long index) {
        if (index < firstIndex || index > lastIndex()) {
            throw new IllegalArgumentException("no entry at index " + index);
        }
        return (int) (index - firstIndex);
    }
}
