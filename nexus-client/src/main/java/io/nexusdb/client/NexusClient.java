package io.nexusdb.client;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.nexusdb.rpc.v1.CompareAndSetRequest;
import io.nexusdb.rpc.v1.DeleteRequest;
import io.nexusdb.rpc.v1.Entry;
import io.nexusdb.rpc.v1.GetRequest;
import io.nexusdb.rpc.v1.GetResponse;
import io.nexusdb.rpc.v1.NexusKvGrpc;
import io.nexusdb.rpc.v1.PutRequest;
import io.nexusdb.rpc.v1.ScanRequest;
import io.nexusdb.rpc.v1.ScanResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Blocking client for {@code NexusKv}. Closes the channel on {@link #close()}.
 *
 * <p>Every mutation carries a random {@code client_id} and a per-client
 * monotonically increasing {@code request_id}. On a replicated cluster the
 * server records applied ids and returns the saved result for a retried id
 * instead of executing the mutation twice. Explicit-id overloads exist so
 * tests can retry the same mutation on purpose; normal callers should use
 * the plain methods and let each call take the next id.
 */
public final class NexusClient implements AutoCloseable {

    public record Entry(byte[] key, byte[] value) {
        public Entry {
            key = key.clone();
            value = value.clone();
        }
    }

    private final ManagedChannel channel;
    private final NexusKvGrpc.NexusKvBlockingStub stub;
    private final String clientId;
    private final AtomicLong requestSequence = new AtomicLong();

    private NexusClient(ManagedChannel channel) {
        this.channel = channel;
        this.stub = NexusKvGrpc.newBlockingStub(channel);
        this.clientId = UUID.randomUUID().toString();
    }

    public static NexusClient connect(String host, int port) {
        Objects.requireNonNull(host, "host");
        ManagedChannel channel = NettyChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .maxInboundMessageSize(4 * 1024 * 1024)
                .build();
        return new NexusClient(channel);
    }

    /** The id attached to every mutation from this client instance. */
    public String clientId() {
        return clientId;
    }

    public void put(byte[] key, byte[] value) {
        put(clientId, requestSequence.incrementAndGet(), key, value);
    }

    /** Mutation with an explicit id — for tests that retry on purpose. */
    public void put(String clientId, long requestId, byte[] key, byte[] value) {
        stub.put(PutRequest.newBuilder()
                .setKey(ByteString.copyFrom(key))
                .setValue(ByteString.copyFrom(value))
                .setClientId(clientId)
                .setRequestId(requestId)
                .build());
    }

    public Optional<byte[]> get(byte[] key) {
        GetResponse response = stub.get(GetRequest.newBuilder().setKey(ByteString.copyFrom(key)).build());
        if (!response.getFound()) {
            return Optional.empty();
        }
        return Optional.of(response.getValue().toByteArray());
    }

    public boolean delete(byte[] key) {
        return delete(clientId, requestSequence.incrementAndGet(), key);
    }

    /** Mutation with an explicit id — for tests that retry on purpose. */
    public boolean delete(String clientId, long requestId, byte[] key) {
        return stub.delete(DeleteRequest.newBuilder()
                .setKey(ByteString.copyFrom(key))
                .setClientId(clientId)
                .setRequestId(requestId)
                .build()).getRemoved();
    }

    /**
     * @param expected current value, or {@code null} when the key must be absent
     * @param update new value, or {@code null} to delete the key
     */
    public boolean compareAndSet(byte[] key, byte[] expected, byte[] update) {
        return compareAndSet(clientId, requestSequence.incrementAndGet(), key, expected, update);
    }

    /** Mutation with an explicit id — for tests that retry on purpose. */
    public boolean compareAndSet(String clientId, long requestId, byte[] key, byte[] expected, byte[] update) {
        CompareAndSetRequest.Builder request = CompareAndSetRequest.newBuilder()
                .setKey(ByteString.copyFrom(key))
                .setClientId(clientId)
                .setRequestId(requestId);
        if (expected != null) {
            request.setHasExpected(true).setExpected(ByteString.copyFrom(expected));
        }
        if (update != null) {
            request.setHasUpdate(true).setUpdate(ByteString.copyFrom(update));
        }
        return stub.compareAndSet(request.build()).getApplied();
    }

    public List<Entry> scan(byte[] startInclusive, byte[] endExclusive, int limit) {
        ScanRequest.Builder request = ScanRequest.newBuilder().setLimit(limit);
        if (startInclusive != null) {
            request.setHasStart(true).setStartInclusive(ByteString.copyFrom(startInclusive));
        }
        if (endExclusive != null) {
            request.setHasEnd(true).setEndExclusive(ByteString.copyFrom(endExclusive));
        }
        ScanResponse response = stub.scan(request.build());
        List<Entry> entries = new ArrayList<>(response.getEntriesCount());
        for (io.nexusdb.rpc.v1.Entry entry : response.getEntriesList()) {
            entries.add(new Entry(entry.getKey().toByteArray(), entry.getValue().toByteArray()));
        }
        return List.copyOf(entries);
    }

    /**
     * Extracts the leader hint carried in a {@code FAILED_PRECONDITION}
     * description of the form {@code not leader; leader=<host:port>}, or
     * {@link Optional#empty()} when the failure carries no hint.
     */
    public static Optional<String> leaderHintOf(StatusRuntimeException failure) {
        Objects.requireNonNull(failure, "failure");
        if (failure.getStatus().getCode() != Status.Code.FAILED_PRECONDITION) {
            return Optional.empty();
        }
        String description = failure.getStatus().getDescription();
        if (description == null || !description.startsWith("not leader; leader=")) {
            return Optional.empty();
        }
        String hint = description.substring("not leader; leader=".length()).trim();
        return hint.isEmpty() ? Optional.empty() : Optional.of(hint);
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }

    static String describe(StatusRuntimeException failure) {
        return failure.getStatus().getCode() + ": " + failure.getStatus().getDescription();
    }
}
