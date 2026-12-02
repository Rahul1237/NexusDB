package io.nexusdb.common;

import java.util.zip.CRC32C;

/**
 * Castagnoli CRC32C, the JDK implementation of the same polynomial.
 */
public final class Checksums {

    private Checksums() {
    }

    public static int crc32c(byte[] data, int offset, int length) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (offset < 0 || length < 0 || offset > data.length || length > data.length - offset) {
            throw new IllegalArgumentException("checksum range is outside the array");
        }
        CRC32C crc = new CRC32C();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }
}
