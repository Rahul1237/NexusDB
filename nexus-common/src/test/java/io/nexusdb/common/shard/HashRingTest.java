package io.nexusdb.common.shard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class HashRingTest {

    @Test
    void sameKeyMapsToSameShard() {
        HashRing ring = new HashRing(4);
        for (int i = 0; i < 200; i++) {
            byte[] key = ("key-" + i).getBytes(StandardCharsets.UTF_8);
            int first = ring.shardOf(key);
            assertEquals(first, ring.shardOf(key), "key " + i);
            assertTrue(first >= 0 && first < 4);
        }
    }

    @Test
    void sameRingConfigurationAgrees() {
        HashRing first = new HashRing(8);
        HashRing second = new HashRing(8);
        for (int i = 0; i < 200; i++) {
            byte[] key = ("key-" + i).getBytes(StandardCharsets.UTF_8);
            assertEquals(first.shardOf(key), second.shardOf(key));
        }
    }

    @Test
    void distributionOverFixedKeysIsEven() {
        int shards = 8;
        HashRing ring = new HashRing(shards);
        int keys = 10_000;
        long[] counts = new long[shards];
        for (int i = 0; i < keys; i++) {
            counts[ring.shardOf(("key-" + i).getBytes(StandardCharsets.UTF_8))]++;
        }
        double fair = (double) keys / shards;
        for (int shard = 0; shard < shards; shard++) {
            assertTrue(
                    counts[shard] > fair * 0.5 && counts[shard] < fair * 1.5,
                    "shard " + shard + " got " + counts[shard] + " of " + keys);
        }
    }

    @Test
    void rejectsEmptyRing() {
        assertThrows(IllegalArgumentException.class, () -> new HashRing(0));
        assertThrows(IllegalArgumentException.class, () -> new HashRing(1, 0));
    }

    @Property(tries = 50)
    void anyKeyMapsIntoRangeForAnyShardCount(@ForAll("shards") int shards, @ForAll("keys") List<byte[]> keys) {
        HashRing ring = new HashRing(shards);
        for (byte[] key : keys) {
            int shard = ring.shardOf(key);
            assertTrue(shard >= 0 && shard < shards, "shard " + shard + " of " + shards);
        }
    }

    @Provide("shards")
    Arbitrary<Integer> shards() {
        return Arbitraries.integers().between(1, 16);
    }

    @Provide("keys")
    Arbitrary<List<byte[]>> keys() {
        return Arbitraries.bytes()
                .array(byte[].class)
                .ofMinSize(0)
                .ofMaxSize(64)
                .list()
                .ofMaxSize(128);
    }
}
