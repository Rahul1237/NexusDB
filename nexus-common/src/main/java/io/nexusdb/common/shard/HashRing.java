package io.nexusdb.common.shard;

import java.util.Arrays;
import java.util.Objects;

/**
 * Consistent hash ring that maps keys to shards.
 *
 * <p>Each shard owns {@code vnodesPerShard} virtual nodes (the architecture
 * fixes 128). Virtual node {@code i} of shard {@code s} hashes the label
 * {@code "shard-" + s + "-vnode-" + i}; the ring sorts those hashes once at
 * construction. A key maps to the shard of the first virtual node at or after
 * the key's hash, wrapping to the first virtual node past the end.
 *
 * <p>The mapping is a pure function of the shard count: two rings built with
 * the same count agree on every key.
 */
public final class HashRing {

    public static final int DEFAULT_VNODES_PER_SHARD = 128;

    private final int shards;
    private final long[] points;
    private final int[] owners;

    public HashRing(int shards) {
        this(shards, DEFAULT_VNODES_PER_SHARD);
    }

    public HashRing(int shards, int vnodesPerShard) {
        if (shards < 1) {
            throw new IllegalArgumentException("shards must be >= 1");
        }
        if (vnodesPerShard < 1) {
            throw new IllegalArgumentException("vnodesPerShard must be >= 1");
        }
        this.shards = shards;
        long[] rawPoints = new long[shards * vnodesPerShard];
        int[] rawOwners = new int[shards * vnodesPerShard];
        int at = 0;
        for (int shard = 0; shard < shards; shard++) {
            for (int vnode = 0; vnode < vnodesPerShard; vnode++) {
                rawPoints[at] = Fnv1a.hash64("shard-" + shard + "-vnode-" + vnode);
                rawOwners[at] = shard;
                at++;
            }
        }
        Integer[] order = new Integer[rawPoints.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Long.compareUnsigned(rawPoints[a], rawPoints[b]));
        this.points = new long[rawPoints.length];
        this.owners = new int[rawPoints.length];
        for (int i = 0; i < order.length; i++) {
            this.points[i] = rawPoints[order[i]];
            this.owners[i] = rawOwners[order[i]];
        }
    }

    public int shards() {
        return shards;
    }

    /**
     * @return the shard that owns {@code key}, in {@code [0, shards)}
     */
    public int shardOf(byte[] key) {
        Objects.requireNonNull(key, "key");
        long hash = Fnv1a.hash64(key);
        int low = 0;
        int high = points.length - 1;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (Long.compareUnsigned(points[mid], hash) < 0) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return owners[low];
    }
}
