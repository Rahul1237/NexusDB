package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.common.CorruptionException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileRaftLogTest {

    @Test
    void appendsAndRecoversAcrossReopen(@TempDir Path directory) throws Exception {
        LogEntry first = new LogEntry(1, "put:k=v1".getBytes(StandardCharsets.UTF_8));
        LogEntry second = new LogEntry(2, new byte[0]);
        try (FileRaftLog log = new FileRaftLog(directory)) {
            log.append(first);
            log.append(second);
            assertEquals(2, log.lastIndex());
            assertEquals(1, log.termAt(1));
            assertArrayEquals("put:k=v1".getBytes(StandardCharsets.UTF_8), log.entryAt(1).command());
            assertEquals(2, log.entryAt(2).term());
        }

        try (FileRaftLog log = new FileRaftLog(directory)) {
            assertEquals(2, log.lastIndex());
            assertEquals(1, log.firstIndex());
            assertArrayEquals("put:k=v1".getBytes(StandardCharsets.UTF_8), log.entryAt(1).command());
            assertEquals(2, log.entryAt(2).term());
            LogEntry third = new LogEntry(2, "put:k=v2".getBytes(StandardCharsets.UTF_8));
            log.append(third);
            assertEquals(3, log.lastIndex());
        }
    }

    @Test
    void tornTrailingRecordIsTruncatedOnOpen(@TempDir Path directory) throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            log.append(new LogEntry(1, "one".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(1, "two".getBytes(StandardCharsets.UTF_8)));
        }
        Path file = directory.resolve(FileRaftLog.LOG_FILE);
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file,
                java.nio.file.StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 5);
        }
        try (FileRaftLog log = new FileRaftLog(directory)) {
            assertEquals(1, log.lastIndex());
            assertArrayEquals("one".getBytes(StandardCharsets.UTF_8), log.entryAt(1).command());
        }
    }

    @Test
    void corruptRecordWithValidSuccessorRefusesToOpen(@TempDir Path directory) throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            log.append(new LogEntry(1, "one".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(1, "two".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(2, "three".getBytes(StandardCharsets.UTF_8)));
        }
        Path file = directory.resolve(FileRaftLog.LOG_FILE);
        byte[] bytes = Files.readAllBytes(file);
        int firstRecordAt = 16;
        int firstRecordLen = java.nio.ByteBuffer.wrap(bytes, firstRecordAt, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
        int corruptAt = firstRecordAt + firstRecordLen + 20; // inside the second record's payload area
        bytes[corruptAt] = (byte) (bytes[corruptAt] ^ 0xFF);
        Files.write(file, bytes);

        assertThrows(CorruptionException.class, () -> new FileRaftLog(directory));
    }

    @Test
    void truncateFromFirstIndexSurvivesReopen(@TempDir Path directory) throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            log.append(new LogEntry(1, "a".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(1, "b".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(1, "c".getBytes(StandardCharsets.UTF_8)));
            log.truncateFrom(2);
            assertEquals(1, log.lastIndex());
            log.append(new LogEntry(2, "d".getBytes(StandardCharsets.UTF_8)));
            assertEquals(2, log.lastIndex());
        }
        try (FileRaftLog log = new FileRaftLog(directory)) {
            assertEquals(2, log.lastIndex());
            assertArrayEquals("d".getBytes(StandardCharsets.UTF_8), log.entryAt(2).command());
        }
    }

    @Test
    void compactThroughPersistsFirstIndex(@TempDir Path directory) throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            log.append(new LogEntry(1, "a".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(1, "b".getBytes(StandardCharsets.UTF_8)));
            log.append(new LogEntry(2, "c".getBytes(StandardCharsets.UTF_8)));
            log.compactThrough(2);
            assertEquals(3, log.lastIndex());
            assertEquals(3, log.firstIndex());
        }
        try (FileRaftLog log = new FileRaftLog(directory)) {
            assertEquals(3, log.lastIndex());
            assertEquals(3, log.firstIndex());
            assertArrayEquals("c".getBytes(StandardCharsets.UTF_8), log.entryAt(3).command());
            assertEquals(2, log.termAt(3));
        }
    }

    @Test
    void batchedAppendsWriteEagerlyAndForceOnce(@TempDir Path directory) throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            long baseline = log.forceCount();
            log.appendBatched(java.util.List.of(
                    new LogEntry(1, "a".getBytes(StandardCharsets.UTF_8)),
                    new LogEntry(1, "b".getBytes(StandardCharsets.UTF_8)),
                    new LogEntry(1, "c".getBytes(StandardCharsets.UTF_8))));
            assertEquals(3, log.lastIndex());
            // Eager write: a force would pay per entry; the batch must not.
            assertEquals(baseline, log.forceCount());
            assertTrue(Files.size(directory.resolve(FileRaftLog.LOG_FILE)) > 16);
            log.flush();
            assertEquals(baseline + 1, log.forceCount());
            // Unflushed records survive graceful close (close forces) and reopen.
            long afterFlush = log.forceCount();
            log.close();
            assertEquals(afterFlush + 1, log.forceCount());
        }
        try (FileRaftLog log = new FileRaftLog(directory)) {
            assertEquals(3, log.lastIndex());
            assertArrayEquals("b".getBytes(StandardCharsets.UTF_8), log.entryAt(2).command());
        }
    }
}
