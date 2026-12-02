package io.nexusdb.client;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.nexusdb.common.shard.HashRing;
import io.nexusdb.common.shard.ShardConfig;
import io.nexusdb.common.shard.ShardMember;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Client-side sharding: hashes each key to a shard and routes the call to
 * that shard's leader.
 *
 * <p>Every shard is an independent Raft group. The first connection goes to
 * a config member; a {@code FAILED_PRECONDITION} status with a
 * {@code leader=} hint redirects the shard's connection to that address and
 * retries the same call, including the same {@code client_id}/{@code
 * request_id} for mutations. {@code UNAVAILABLE} (no quorum in the
 * shard) is not retried and propagates, while other shards keep working.
 *
 * <p>The ring assigns by position in the config list: shard index {@code i}
 * in {@link HashRing} is the {@code i}-th shard of the config.
 *
 * <p>{@link #scan} fans out to every shard and merges the results.
 */
public final class ShardedClient implements AutoCloseable {

    private static final int MAX_REDIRECTS = 8;

    private final ShardConfig config;
    private final HashRing ring;
    private final String clientId = UUID.randomUUID().toString();
    private final AtomicLong requestSequence = new AtomicLong();
    private final Map<Integer, NexusClient> routes = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public ShardedClient(ShardConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.ring = new HashRing(config.shardCount());
    }

    /** The id attached to mutations from this client, stable across redirects. */
    public String clientId() {
        return clientId;
    }

    /** The id of the shard that owns {@code key}. */
    public int shardOf(byte[] key) {
        return shardAt(positionOf(key)).id();
    }

    public void put(byte[] key, byte[] value) {
        long requestId = requestSequence.incrementAndGet();
        call(key, client -> {
            client.put(clientId, requestId, key, value);
            return null;
        });
    }

    public Optional<byte[]> get(byte[] key) {
        return call(key, client -> client.get(key));
    }

    public boolean delete(byte[] key) {
        long requestId = requestSequence.incrementAndGet();
        return call(key, client -> client.delete(clientId, requestId, key));
    }

    public boolean compareAndSet(byte[] key, byte[] expected, byte[] update) {
        long requestId = requestSequence.incrementAndGet();
        return call(key, client -> client.compareAndSet(clientId, requestId, key, expected, update));
    }

    /**
     * Fan-out scan: each shard contributes its top {@code limit} entries and
     * the merged result is truncated to {@code limit}.
     */
    public List<NexusClient.Entry> scan(byte[] startInclusive, byte[] endExclusive, int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be >= 0");
        }
        List<NexusClient.Entry> merged = new ArrayList<>();
        for (int position = 0; position < config.shardCount(); position++) {
            int shard = position;
            merged.addAll(callAt(shard, client -> client.scan(startInclusive, endExclusive, limit)));
        }
        merged.sort((left, right) -> compareUnsigned(left.key(), right.key()));
        return merged.size() <= limit ? List.copyOf(merged) : List.copyOf(merged.subList(0, limit));
    }

    @Override
    public void close() {
        closed = true;
        for (NexusClient client : routes.values()) {
            client.close();
        }
        routes.clear();
    }

    private int positionOf(byte[] key) {
        Objects.requireNonNull(key, "key");
        return ring.shardOf(key);
    }

    private ShardConfig.Shard shardAt(int position) {
        return config.shards().get(position);
    }

    private <T> T call(byte[] key, Function<NexusClient, T> op) {
        return callAt(positionOf(key), op);
    }

    private <T> T callAt(int position, Function<NexusClient, T> op) {
        if (closed) {
            throw new IllegalStateException("client is closed");
        }
        for (int attempt = 0; attempt < MAX_REDIRECTS; attempt++) {
            NexusClient client = clientFor(position);
            try {
                return op.apply(client);
            } catch (StatusRuntimeException failure) {
                if (failure.getStatus().getCode() != Status.Code.FAILED_PRECONDITION) {
                    throw failure;
                }
                int currentAttempt = attempt;
                String address = NexusClient.leaderHintOf(failure)
                        .orElseGet(() -> memberAfter(position, currentAttempt));
                reconnect(position, address);
            }
        }
        throw new StatusRuntimeException(
                Status.FAILED_PRECONDITION.withDescription("no leader found after " + MAX_REDIRECTS + " redirects"));
    }

    private NexusClient clientFor(int position) {
        NexusClient existing = routes.get(position);
        if (existing != null) {
            return existing;
        }
        ShardMember member = shardAt(position).members().get(0);
        NexusClient client = NexusClient.connect(member.host(), member.port());
        NexusClient raced = routes.putIfAbsent(position, client);
        if (raced != null) {
            client.close();
            return raced;
        }
        return client;
    }

    private void reconnect(int position, String address) {
        int colon = address.lastIndexOf(':');
        if (colon < 0) {
            throw new IllegalStateException("malformed leader hint: " + address);
        }
        NexusClient fresh =
                NexusClient.connect(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1)));
        NexusClient previous = routes.put(position, fresh);
        if (previous != null) {
            previous.close();
        }
    }

    private String memberAfter(int position, int attempt) {
        List<ShardMember> members = shardAt(position).members();
        return members.get((attempt + 1) % members.size()).address();
    }

    /** Unsigned lexicographic order, the key order of the B+ tree. */
    static int compareUnsigned(byte[] left, byte[] right) {
        return java.util.Arrays.compareUnsigned(left, right);
    }
}
