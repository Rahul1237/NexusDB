package io.nexusdb.benchmark;

import java.util.Objects;
import java.util.Random;

/**
 * Scrambled zipfian-style key generator (pattern after YCSB's
 * ScrambledZipfianGenerator, seeded so runs are reproducible).
 * Draws an item index from the zipfian distribution over [0, itemCount),
 * then xors it with a per-instance salt so sequential draws don't hit the
 * B+ tree in worst-case sorted order.
 */
public final class Zipfian {
    private final int itemCount;
    private final double[] cumulative;   // cdf[i] = P(rank <= i)
    private final long xorSalt;
    private final Random random;

    public Zipfian(long itemCount, double theta, long seed) {
        if (itemCount <= 0 || itemCount > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("itemCount out of range: " + itemCount);
        }
        Objects.requireNonNull(seed, "seed");
        this.itemCount = (int) itemCount;
        this.cumulative = new double[this.itemCount];
        double thetaClamped = Math.max(0, theta);
        double sum = 0.0;
        for (int i = 1; i <= this.itemCount; i++) {
            sum += 1.0 / Math.pow(i, thetaClamped);
        }
        double acc = 0.0;
        for (int i = 1; i <= this.itemCount; i++) {
            acc += 1.0 / Math.pow(i, thetaClamped);
            cumulative[i - 1] = acc / sum;
        }
        this.random = new Random(seed);
        this.xorSalt = random.nextLong() >> 1;
    }

    /** Next key index in [0, itemCount), drawn from the zipfian distribution. */
    public long nextIndex() {
        double r = random.nextDouble();
        int lo = 0;
        int hi = cumulative.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cumulative[mid] < r) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return scramble(lo);
    }

    private long scramble(long index) {
        long scrambled = index ^ xorSalt;
        return Math.floorMod(scrambled, (long) itemCount);
    }

    /** Formats a key the way WorkloadRunner writes it: {@code key-%0Nd}. */
    public static String key(long index, long digits) {
        return String.format("key-%0" + digits + "d", index);
    }
}
