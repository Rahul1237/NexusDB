package io.nexusdb.raft;

import java.util.Arrays;
import java.util.Objects;

/**
 * One Raft log entry. Index 1 is the first real entry. Index 0 is the empty sentinel.
 */
public record LogEntry(long term, byte[] command) {

    public LogEntry {
        if (term < 0) {
            throw new IllegalArgumentException("term must be >= 0");
        }
        command = command == null ? new byte[0] : command.clone();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LogEntry that)) {
            return false;
        }
        return term == that.term && Arrays.equals(command, that.command);
    }

    @Override
    public int hashCode() {
        return Objects.hash(term, Arrays.hashCode(command));
    }

    @Override
    public String toString() {
        return "LogEntry[term=" + term + ", bytes=" + command.length + "]";
    }
}
