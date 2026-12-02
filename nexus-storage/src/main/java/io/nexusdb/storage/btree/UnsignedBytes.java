package io.nexusdb.storage.btree;

/**
 * Unsigned lexicographic order. A byte of {@code 0xFF} sorts after a byte of {@code 0x7F}.
 */
public final class UnsignedBytes {

    private UnsignedBytes() {
    }

    public static int compare(byte[] left, byte[] right) {
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int difference = (left[i] & 0xFF) - (right[i] & 0xFF);
            if (difference != 0) {
                return difference;
            }
        }
        return left.length - right.length;
    }
}
