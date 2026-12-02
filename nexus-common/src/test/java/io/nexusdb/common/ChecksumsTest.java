package io.nexusdb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ChecksumsTest {

    /** Published check value for CRC-32C of the ASCII digits. CRC-32 is a different value. */
    @Test
    void crc32cMatchesTheCastagnoliCheckValue() {
        byte[] digits = "123456789".getBytes(StandardCharsets.US_ASCII);
        assertEquals(0xE3069283, Checksums.crc32c(digits, 0, digits.length));
    }
}
