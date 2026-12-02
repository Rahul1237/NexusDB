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
import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.engine.LocalEngine;
import java.util.List;
import java.util.Optional;

/**
 * Unary handlers that call {@link LocalEngine}. Oversized keys and values become {@code INVALID_ARGUMENT}.
 */
final class NexusKvService extends NexusKvGrpc.NexusKvImplBase {

    private final LocalEngine engine;
    private final MetricsRegistry metrics;

    NexusKvService(LocalEngine engine, MetricsRegistry metrics) {
        this.engine = engine;
        this.metrics = metrics;
    }

    NexusKvService(LocalEngine engine) {
        this(engine, new MetricsRegistry());
    }

    @Override
    public void put(PutRequest request, StreamObserver<PutResponse> responseObserver) {
        try {
            engine.put(request.getKey().toByteArray(), request.getValue().toByteArray());
            metrics.inc("kv_put_total");
            responseObserver.onNext(PutResponse.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException failure) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void get(GetRequest request, StreamObserver<GetResponse> responseObserver) {
        try {
            Optional<byte[]> value = engine.get(request.getKey().toByteArray());
            metrics.inc("kv_get_total");
            GetResponse.Builder response = GetResponse.newBuilder().setFound(value.isPresent());
            value.ifPresent(bytes -> response.setValue(ByteString.copyFrom(bytes)));
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException failure) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void delete(DeleteRequest request, StreamObserver<DeleteResponse> responseObserver) {
        try {
            boolean removed = engine.delete(request.getKey().toByteArray());
            metrics.inc("kv_delete_total");
            responseObserver.onNext(DeleteResponse.newBuilder().setRemoved(removed).build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException failure) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void compareAndSet(CompareAndSetRequest request, StreamObserver<CompareAndSetResponse> responseObserver) {
        try {
            byte[] expected = request.getHasExpected() ? request.getExpected().toByteArray() : null;
            byte[] update = request.getHasUpdate() ? request.getUpdate().toByteArray() : null;
            boolean applied = engine.compareAndSet(request.getKey().toByteArray(), expected, update);
            metrics.inc("kv_cas_total");
            responseObserver.onNext(CompareAndSetResponse.newBuilder().setApplied(applied).build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException failure) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void scan(ScanRequest request, StreamObserver<ScanResponse> responseObserver) {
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
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (IllegalArgumentException failure) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(failure.getMessage()).asRuntimeException());
        }
    }
}
