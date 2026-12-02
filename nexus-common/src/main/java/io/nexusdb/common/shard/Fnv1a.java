package io.nexusdb.common.shard;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 64-bit FNV-1a hash with a Murmur-style {@code fmix64} finalizer.
 * Non-cryptographic, and used for key routing only. The finalizer is needed
 * because raw FNV-1a has a weak avalanche: sequential keys like
 * {@code "key-0"}..{@code "key-9999"} cluster in ring space.
 */
public final class Fnv1a {

    public static final long OFFSET_BASIS = 0xcbf29ce484222325L;
    public static final long PRIME = 0x100000001b3L;

    private Fnv1a() {
    }

    /** Hashes the whole array. The result is interpreted unsigned by callers. */
    public static long hash64(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        long hash = OFFSET_BASIS;
        for (byte value : bytes) {
            hash ^= value & 0xffL;
            hash *= PRIME;
        }
        return fmix64(hash);
    }

    /** Hashes the UTF-8 bytes of {@code text}. */
    public static long hash64(String text) {
        Objects.requireNonNull(text, "text");
        return hash64(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Murmur-style 64-bit avalanche mix (deterministic). */
    static long fmix64(long hash) {
        hash ^= hash >>> 33;
        hash *= 0xff51afd7ed558ccdL;
        hash ^= hash >>> 33;
        hash *= 0xc4ceb9fe1a85ec53L;
        hash ^= hash >>> 33;
        return hash;
    }
}
