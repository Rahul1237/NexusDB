package io.nexusdb.server;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.nexusdb.common.metrics.MetricsRegistry;
import io.nexusdb.rpc.v1.CompareAndSetRequest;
import io.nexusdb.rpc.v1.CompareAndSetResponse;
import io.nexusdb.rpc.v1.DeleteRequest;
import io.nexusdb.rpc.v1.DeleteResponse;
import io.nexusdb.rpc.v1.Entry;
import io.nexusdb.rpc.v1.GetRequest;
import io.nexusdb.rpc.v1.GetResponse;
import io.nexusdb.rpc.v1.NexusKvGrpc;
import io.nexusdb.rpc.v1.PutRequest;
import io.nexusdb.rpc.v1.PutResponse;
import io.nexusdb.rpc.v1.ScanRequest;
import io.nexusdb.rpc.v1.ScanResponse;
import io.nexusdb.raft.RaftNode;
import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.engine.LocalEngine;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Replicated {@code NexusKv} service. Mutations go through Raft on the leader. Reads are
 * leader-applied: the leader waits until it has committed an entry from its own term and
 * applied the commit index, then reads. Followers reject reads and writes with
 * {@code FAILED_PRECONDITION} and a leader hint.
 * A mutation that cannot reach a majority within the deadline fails with {@code UNAVAILABLE}.
 */
final class ReplicatedKvService extends NexusKvGrpc.NexusKvImplBase {

    static final long MUTATION_TIMEOUT_MS = 2_000;
    static final long READ_TIMEOUT_MS = 2_000;

    private final AtomicReference<RaftNode> node;
    private final KvStateMachine machine;
    private final LocalEngine engine;
    private final Supplier<String> leaderHint;
    private final MetricsRegistry metrics;

    ReplicatedKvService(
            AtomicReference<RaftNode> node, KvStateMachine machine, LocalEngine engine, Supplier<String> leaderHint, MetricsRegistry metrics) {
        this.node = node;
        this.machine = machine;
        this.engine = engine;
        this.leaderHint = leaderHint;
        this.metrics = metrics;
    }

    @Override
    public void put(PutRequest request, StreamObserver<PutResponse> observer) {
        ReplicatedCommand command;
        try {
            command = ReplicatedCommand.put(
                    request.getClientId(), request.getRequestId(), request.getKey().toByteArray(), request.getValue().toByteArray());
        } catch (RuntimeException failure) {
            fail(observer, failure);
            return;
        }
        byte[] result = mutate(command, observer);
        if (result != null) {
            metrics.inc("kv_put_total");
            observer.onNext(PutResponse.getDefaultInstance());
            observer.onCompleted();
        }
    }

    @Override
    public void delete(DeleteRequest request, StreamObserver<DeleteResponse> observer) {
        ReplicatedCommand command =
                ReplicatedCommand.delete(request.getClientId(), request.getRequestId(), request.getKey().toByteArray());
        byte[] result = mutate(command, observer);
        if (result != null) {
            metrics.inc("kv_delete_total");
            observer.onNext(DeleteResponse.newBuilder().setRemoved(result[0] != 0).build());
            observer.onCompleted();
        }
    }

    @Override
    public void compareAndSet(CompareAndSetRequest request, StreamObserver<CompareAndSetResponse> observer) {
        byte[] expected = request.getHasExpected() ? request.getExpected().toByteArray() : null;
        byte[] update = request.getHasUpdate() ? request.getUpdate().toByteArray() : null;
        ReplicatedCommand command =
                ReplicatedCommand.cas(request.getClientId(), request.getRequestId(), request.getKey().toByteArray(), expected, update);
        byte[] result = mutate(command, observer);
        if (result != null) {
            metrics.inc("kv_cas_total");
            observer.onNext(CompareAndSetResponse.newBuilder().setApplied(result[0] != 0).build());
            observer.onCompleted();
        }
    }

    @Override
    public void get(GetRequest request, StreamObserver<GetResponse> observer) {
        if (!requireLeader(observer)) {
            return;
        }
        RaftNode leader = node.get();
        if (!confirmLeadership(leader)) {
            metrics.inc("kv_unavailable_total");
            fail(observer, Status.UNAVAILABLE.withDescription("leader did not confirm leadership for reads").asRuntimeException());
            return;
        }
        if (!awaitApplied(leader, READ_TIMEOUT_MS)) {
            metrics.inc("kv_unavailable_total");
            fail(observer, Status.UNAVAILABLE.withDescription("leader did not apply its commit index").asRuntimeException());
            return;
        }
        try {
            Optional<byte[]> value = engine.get(request.getKey().toByteArray());
            metrics.inc("kv_get_total");
            GetResponse.Builder response = GetResponse.newBuilder().setFound(value.isPresent());
            value.ifPresent(bytes -> response.setValue(ByteString.copyFrom(bytes)));
            observer.onNext(response.build());
            observer.onCompleted();
        } catch (IllegalArgumentException failure) {
            fail(observer, failure);
        }
    }

    @Override
    public void scan(ScanRequest request, StreamObserver<ScanResponse> observer) {
        if (!requireLeader(observer)) {
            return;
        }
        RaftNode leader = node.get();
        if (!confirmLeadership(leader)) {
            metrics.inc("kv_unavailable_total");
            fail(observer, Status.UNAVAILABLE.withDescription("leader did not confirm leadership for reads").asRuntimeException());
            return;
        }
        if (!awaitApplied(leader, READ_TIMEOUT_MS)) {
            metrics.inc("kv_unavailable_total");
            fail(observer, Status.UNAVAILABLE.withDescription("leader did not apply its commit index").asRuntimeException());
            return;
        }
        try {
            byte[] start = request.getHasStart() ? request.getStartInclusive().toByteArray() : null;
            byte[] end = request.getHasEnd() ? request.getEndExclusive().toByteArray() : null;
            List<BplusTree.Entry> entries = engine.scan(start, end, request.getLimit());
            metrics.inc("kv_scan_total");
            ScanResponse.Builder response = ScanResponse.newBuilder();
            for (BplusTree.Entry entry : entries) {
                response.addEntries(Entry.newBuilder()
                        .setKey(ByteString.copyFrom(entry.key()))
                        .setValue(ByteString.copyFrom(entry.value()))
                        .build());
            }
            observer.onNext(response.build());
            observer.onCompleted();
        } catch (IllegalArgumentException failure) {
            fail(observer, failure);
        }
    }

    private byte[] mutate(ReplicatedCommand command, StreamObserver<?> observer) {
        if (command.clientId().isEmpty()) {
            fail(observer, new IllegalArgumentException("client_id is required in replicated mode"));
            return null;
        }
        if (!requireLeader(observer)) {
            return null;
        }
        if (command.key().length < 1 || command.key().length > BplusTree.MAX_KEY_LENGTH) {
            fail(observer, new IllegalArgumentException("key length must be 1 to " + BplusTree.MAX_KEY_LENGTH + " bytes"));
            return null;
        }
        if (command.update() != null && command.update().length > BplusTree.MAX_VALUE_LENGTH) {
            fail(observer, new IllegalArgumentException("value length must be 0 to " + BplusTree.MAX_VALUE_LENGTH + " bytes"));
            return null;
        }
        RaftNode leader = node.get();
        if (!leader.propose(command.encode())) {
            fail(observer, Status.FAILED_PRECONDITION.withDescription(notLeaderDescription()).asRuntimeException());
            return null;
        }
        long index = leader.log().lastIndex();
        long deadline = System.currentTimeMillis() + MUTATION_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (machine.lastApplied() >= index) {
                return machine.resultFor(command.clientId(), command.requestId())
                        .orElse(new byte[0]);
            }
            if (leader.role() != RaftNode.Role.LEADER) {
                metrics.inc("kv_unavailable_total");
                fail(observer, Status.UNAVAILABLE.withDescription("leadership lost before commit").asRuntimeException());
                return null;
            }
            sleep();
        }
        metrics.inc("kv_unavailable_total");
        fail(observer, Status.UNAVAILABLE.withDescription("no quorum: mutation did not commit").asRuntimeException());
        return null;
    }

    private boolean requireLeader(StreamObserver<?> observer) {
        RaftNode current = node.get();
        if (current == null || current.role() != RaftNode.Role.LEADER) {
            metrics.inc("kv_rejected_total");
            fail(observer, Status.FAILED_PRECONDITION.withDescription(notLeaderDescription()).asRuntimeException());
            return false;
        }
        return true;
    }

    private String notLeaderDescription() {
        String hint = leaderHint.get();
        return hint == null || hint.isEmpty() ? "not leader" : "not leader; leader=" + hint;
    }

    /**
     * ReadIndex: a leader may serve a read only after a majority confirms it
     * still holds its term. Blocking only happens on the request thread, not
     * on the Raft node. Runs before {@link #awaitApplied}; together they
     * linearize the read.
     */
    private boolean confirmLeadership(RaftNode leader) {
        try {
            return leader.confirmLeadership(READ_TIMEOUT_MS).get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException failure) {
            return false;
        }
    }

    /**
     * A leader may serve a read only once it has committed an entry from its own term.
     * Until then the commit index may not cover entries from previous terms.
     * Runs after {@link #confirmLeadership}.
     */
    private boolean awaitApplied(RaftNode leader, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (readReady(leader)) {
                return true;
            }
            sleep();
        }
        return readReady(leader);
    }

    private boolean readReady(RaftNode leader) {
        return leader.commitIndexTerm() == leader.currentTerm()
                && machine.lastApplied() >= leader.commitIndex();
    }

    private static void fail(StreamObserver<?> observer, Throwable failure) {
        if (failure instanceof IllegalArgumentException) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        } else {
            observer.onError(failure);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        }
    }
}
