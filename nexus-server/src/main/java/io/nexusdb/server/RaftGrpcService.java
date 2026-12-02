package io.nexusdb.server;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.nexusdb.raft.RaftMessage;
import io.nexusdb.raft.RaftNode;
import io.nexusdb.rpc.v1.AppendEntriesRequest;
import io.nexusdb.rpc.v1.AppendEntriesResponse;
import io.nexusdb.rpc.v1.InstallSnapshotRequest;
import io.nexusdb.rpc.v1.InstallSnapshotResponse;
import io.nexusdb.rpc.v1.RaftGrpc;
import io.nexusdb.rpc.v1.RaftLogEntry;
import io.nexusdb.rpc.v1.RequestVoteRequest;
import io.nexusdb.rpc.v1.RequestVoteResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Server side of the {@code Raft} service. Responses travel as RPC results through the
 * {@code handle*} methods on {@link RaftNode}.
 */
final class RaftGrpcService extends RaftGrpc.RaftImplBase {

    private final AtomicReference<RaftNode> node;

    RaftGrpcService(AtomicReference<RaftNode> node) {
        this.node = node;
    }

    @Override
    public void requestVote(RequestVoteRequest request, StreamObserver<RequestVoteResponse> observer) {
        RaftNode current = requireNode(observer);
        if (current == null) {
            return;
        }
        RaftMessage.RequestVoteResponse response = current.handleRequestVote(
                new RaftMessage.RequestVote(
                        request.getCandidateId(), 0, request.getTerm(), request.getLastLogIndex(), request.getLastLogTerm()),
                System.currentTimeMillis());
        observer.onNext(RequestVoteResponse.newBuilder()
                .setTerm(response.term())
                .setVoteGranted(response.voteGranted())
                .build());
        observer.onCompleted();
    }

    @Override
    public void appendEntries(AppendEntriesRequest request, StreamObserver<AppendEntriesResponse> observer) {
        RaftNode current = requireNode(observer);
        if (current == null) {
            return;
        }
        List<io.nexusdb.raft.LogEntry> entries = new ArrayList<>(request.getEntriesCount());
        for (RaftLogEntry entry : request.getEntriesList()) {
            entries.add(new io.nexusdb.raft.LogEntry(entry.getTerm(), entry.getCommand().toByteArray()));
        }
        RaftMessage.AppendEntriesResponse response = current.handleAppendEntries(
                new RaftMessage.AppendEntries(
                        request.getLeaderId(),
                        0,
                        request.getTerm(),
                        request.getPrevLogIndex(),
                        request.getPrevLogTerm(),
                        entries,
                        request.getLeaderCommit()),
                System.currentTimeMillis());
        observer.onNext(AppendEntriesResponse.newBuilder()
                .setTerm(response.term())
                .setSuccess(response.success())
                .setMatchIndex(response.matchIndex())
                .setConflictIndex(response.conflictIndex())
                .build());
        observer.onCompleted();
    }

    @Override
    public void installSnapshot(InstallSnapshotRequest request, StreamObserver<InstallSnapshotResponse> observer) {
        RaftNode current = requireNode(observer);
        if (current == null) {
            return;
        }
        RaftMessage.InstallSnapshotResponse response = current.handleInstallSnapshot(
                new RaftMessage.InstallSnapshot(
                        request.getLeaderId(),
                        0,
                        request.getTerm(),
                        request.getLastIncludedIndex(),
                        request.getLastIncludedTerm(),
                        request.getData().toByteArray()),
                System.currentTimeMillis());
        observer.onNext(InstallSnapshotResponse.newBuilder().setTerm(response.term()).build());
        observer.onCompleted();
    }

    private RaftNode requireNode(StreamObserver<?> observer) {
        RaftNode current = node.get();
        if (current == null) {
            observer.onError(Status.UNAVAILABLE.withDescription("raft node is not configured yet").asRuntimeException());
        }
        return current;
    }
}
