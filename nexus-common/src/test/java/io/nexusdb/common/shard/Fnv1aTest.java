package io.nexusdb.common.shard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class Fnv1aTest {

    @Test
    void emptyInputIsMixedOffsetBasis() {
        // fmix64(FNV-1a 64 of nothing), cross-checked with an independent Python implementation.
        assertEquals(0xefd01f60ba992926L, Fnv1a.hash64(new byte[0]));
    }

    @Test
    void knownVectors() {
        // fmix64(FNV-1a 64 of "foobar"), cross-checked with an independent Python implementation.
        assertEquals(0x2c22194922d1672bL, Fnv1a.hash64("foobar"));
        assertEquals(
                Fnv1a.hash64("a"),
                Fnv1a.hash64("a".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sameBytesGiveSameHash() {
        byte[] input = new byte[] {0, 1, -1, 7, 42};
        assertEquals(Fnv1a.hash64(input), Fnv1a.hash64(input.clone()));
    }

    @Test
    void oneByteChangeAlmostAlwaysChangesHash() {
        long base = Fnv1a.hash64("key-1000");
        long changed = Fnv1a.hash64("key-1001");
        assertEquals(false, base == changed);
    }
}
