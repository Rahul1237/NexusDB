package io.nexusdb.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WalTest {

    @TempDir
    Path directory;

    @Test
    void logSequenceNumbersAreFileOffsets() throws Exception {
        try (Wal wal = Wal.create(directory)) {
            long first = wal.append(WalRecord.COMMIT, 0, new byte[0]);
            long second = wal.append(WalRecord.COMMIT, 0, new byte[0]);
            assertEquals(Wal.HEADER_LENGTH, first);
            assertTrue(second > first);
            wal.force();
        }
        byte[] file = Files.readAllBytes(directory.resolve(Wal.FILE_NAME));
        WalRecord first = WalRecord.read(file, Wal.HEADER_LENGTH);
        assertTrue(first.intact());
        assertEquals(Wal.HEADER_LENGTH, first.lsn);
        int secondOffset = Wal.HEADER_LENGTH + first.recordBytes;
        WalRecord second = WalRecord.read(file, secondOffset);
        assertTrue(second.intact());
        assertEquals(secondOffset, second.lsn);
        assertTrue(second.lsn > first.lsn);
    }
}
