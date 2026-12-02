package io.nexusdb.server;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import io.nexusdb.raft.LogEntry;
import io.nexusdb.raft.RaftMessage;
import io.nexusdb.raft.RaftNode;
import io.nexusdb.raft.RaftTransport;
import io.nexusdb.rpc.v1.AppendEntriesRequest;
import io.nexusdb.rpc.v1.AppendEntriesResponse;
import io.nexusdb.rpc.v1.InstallSnapshotRequest;
import io.nexusdb.rpc.v1.RaftGrpc;
import io.nexusdb.rpc.v1.RaftLogEntry;
import io.nexusdb.rpc.v1.RequestVoteRequest;
import io.nexusdb.rpc.v1.RequestVoteResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Sends Raft requests to peers over gRPC and delivers the responses back to the local node.
 * Responses that arrive as RPC results on this node are not sent again, so response messages
 * are dropped here. Calls are asynchronous and never block the Raft node.
 */
final class GrpcRaftTransport implements RaftTransport, AutoCloseable {

    private final Map<Integer, RaftGrpc.RaftStub> stubs = new HashMap<>();
    private final List<ManagedChannel> channels = new java.util.ArrayList<>();
    private final AtomicReference<RaftNode> node;

    GrpcRaftTransport(List<ReplicatedServer.Peer> peers, int selfId, AtomicReference<RaftNode> node) {
        this.node = node;
        for (ReplicatedServer.Peer peer : peers) {
            if (peer.id() == selfId) {
                continue;
            }
            ManagedChannel channel = NettyChannelBuilder.forAddress(peer.host(), peer.port())
                    .usePlaintext()
                    .build();
            channels.add(channel);
            stubs.put(peer.id(), RaftGrpc.newStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS));
        }
    }

    @Override
    public void send(RaftMessage message) {
        switch (message) {
            case RaftMessage.RequestVote vote -> sendVote(vote);
            case RaftMessage.AppendEntries append -> sendAppend(append);
            case RaftMessage.InstallSnapshot snapshot -> sendSnapshot(snapshot);
            case RaftMessage.RequestVoteResponse ignored -> {
            }
            case RaftMessage.AppendEntriesResponse ignored -> {
            }
            case RaftMessage.InstallSnapshotResponse ignored -> {
            }
        }
    }

    private void sendVote(RaftMessage.RequestVote vote) {
        RaftGrpc.RaftStub stub = stubs.get(vote.to());
        if (stub == null) {
            return;
        }
        stub.requestVote(
                RequestVoteRequest.newBuilder()
                        .setCandidateId(vote.from())
                        .setTerm(vote.term())
                        .setLastLogIndex(vote.lastLogIndex())
                        .setLastLogTerm(vote.lastLogTerm())
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(RequestVoteResponse response) {
                        deliver(new RaftMessage.RequestVoteResponse(vote.to(), vote.from(), response.getTerm(), response.getVoteGranted()));
                    }

                    @Override
                    public void onError(Throwable error) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
    }

    private void sendAppend(RaftMessage.AppendEntries append) {
        RaftGrpc.RaftStub stub = stubs.get(append.to());
        if (stub == null) {
            return;
        }
        AppendEntriesRequest.Builder request = AppendEntriesRequest.newBuilder()
                .setLeaderId(append.from())
                .setTerm(append.term())
                .setPrevLogIndex(append.prevLogIndex())
                .setPrevLogTerm(append.prevLogTerm())
                .setLeaderCommit(append.leaderCommit());
        for (LogEntry entry : append.entries()) {
            request.addEntries(RaftLogEntry.newBuilder()
                    .setTerm(entry.term())
                    .setCommand(ByteString.copyFrom(entry.command()))
                    .build());
        }
        stub.appendEntries(
                request.build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(AppendEntriesResponse response) {
                        deliver(new RaftMessage.AppendEntriesResponse(
                                append.to(),
                                append.from(),
                                response.getTerm(),
                                response.getSuccess(),
                                response.getMatchIndex(),
                                response.getConflictIndex()));
                    }

                    @Override
                    public void onError(Throwable error) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
    }

    private void sendSnapshot(RaftMessage.InstallSnapshot snapshot) {
        RaftGrpc.RaftStub stub = stubs.get(snapshot.to());
        if (stub == null) {
            return;
        }
        stub.installSnapshot(
                InstallSnapshotRequest.newBuilder()
                        .setLeaderId(snapshot.from())
                        .setTerm(snapshot.term())
                        .setLastIncludedIndex(snapshot.lastIncludedIndex())
                        .setLastIncludedTerm(snapshot.lastIncludedTerm())
                        .setData(ByteString.copyFrom(snapshot.data()))
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(io.nexusdb.rpc.v1.InstallSnapshotResponse response) {
                        deliver(new RaftMessage.InstallSnapshotResponse(snapshot.to(), snapshot.from(), response.getTerm()));
                    }

                    @Override
                    public void onError(Throwable error) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
    }

    private void deliver(RaftMessage message) {
        RaftNode current = node.get();
        if (current != null) {
            current.receive(message, System.currentTimeMillis());
        }
    }

    @Override
    public void close() {
        for (ManagedChannel channel : channels) {
            channel.shutdownNow();
        }
    }
}
