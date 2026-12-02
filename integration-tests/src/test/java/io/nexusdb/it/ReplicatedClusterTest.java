package io.nexusdb.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.nexusdb.client.NexusClient;
import io.nexusdb.server.ReplicatedServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Three real {@link ReplicatedServer}s on ephemeral ports, replicating over
 * gRPC. Covers commit on the leader, follower rejection, leader failover,
 * client-id idempotency, minority partition, snapshot catch-up of a
 * rejoining follower, and a single-node cluster (reads go through ReadIndex
 * against a sole self-majority).
 */
class ReplicatedClusterTest {

    @TempDir
    Path base;

    private static final byte[] KEY = {1};
    private static final byte[] V1 = {10};
    private static final byte[] V2 = {20};

    private record Cluster(List<ReplicatedServer> servers, List<ReplicatedServer.Peer> peers) implements AutoCloseable {
        @Override
        public void close() {
            for (ReplicatedServer server : servers) {
                server.close();
            }
        }
    }

    private Cluster startCluster(int count) {
        List<ReplicatedServer> servers = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            servers.add(ReplicatedServer.create(base.resolve("n" + i), i, ReplicatedServer.DEFAULT_HOST, 0));
        }
        List<ReplicatedServer.Peer> peers = new ArrayList<>();
        for (int i = 0; i < servers.size(); i++) {
            peers.add(new ReplicatedServer.Peer(i + 1, servers.get(i).host(), servers.get(i).port()));
        }
        for (ReplicatedServer server : servers) {
            server.configurePeers(peers);
        }
        return new Cluster(servers, peers);
    }

    private static ReplicatedServer awaitLeader(Cluster cluster, ReplicatedServer... excluded) {
        Set<ReplicatedServer> skip = Set.of(excluded);
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            for (ReplicatedServer server : cluster.servers()) {
                if (!skip.contains(server) && server.isLeader()) {
                    return server;
                }
            }
            sleep(25);
        }
        throw new AssertionError("no leader elected in 15s");
    }

    private static void awaitCommitIndex(ReplicatedServer server, long index) {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (server.commitIndex() >= index) {
                return;
            }
            sleep(50);
        }
        throw new AssertionError("commit index did not reach " + index + " (was " + server.commitIndex() + ")");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted");
        }
    }

    @Test
    void commitsOnLeaderAndFollowersReject() {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            ReplicatedServer follower = cluster.servers().stream()
                    .filter(server -> server != leader)
                    .findFirst()
                    .orElseThrow();
            try (NexusClient client = NexusClient.connect(leader.host(), leader.port())) {
                client.put(KEY, V1);
                assertArrayEquals(V1, client.get(KEY).orElseThrow());
            }
            try (NexusClient client = NexusClient.connect(follower.host(), follower.port())) {
                StatusRuntimeException read = assertThrows(StatusRuntimeException.class, () -> client.get(KEY));
                assertEquals(Status.Code.FAILED_PRECONDITION, read.getStatus().getCode());
                assertEquals(
                        leader.host() + ":" + leader.port(),
                        NexusClient.leaderHintOf(read).orElseThrow());
                StatusRuntimeException write = assertThrows(
                        StatusRuntimeException.class, () -> client.put(KEY, V2));
                assertEquals(Status.Code.FAILED_PRECONDITION, write.getStatus().getCode());
            }
        }
    }

    @Test
    void failoverPreservesCommittedWrite() {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            try (NexusClient client = NexusClient.connect(leader.host(), leader.port())) {
                client.put(KEY, V1);
            }
            leader.close();
            ReplicatedServer newLeader = awaitLeader(cluster, leader);
            try (NexusClient client = NexusClient.connect(newLeader.host(), newLeader.port())) {
                assertArrayEquals(V1, client.get(KEY).orElseThrow());
            }
        }
    }

    @Test
    void retriedCasReturnsSavedResultWithoutReexecuting() {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            try (NexusClient client = NexusClient.connect(leader.host(), leader.port())) {
                // CAS from absent, with an explicit client id.
                assertTrue(client.compareAndSet("retry-client", 1L, KEY, null, V1));
                // Overwrite with a fresh id.
                client.put(KEY, V2);
                // Retry of the first CAS: saved result is true, and the value must stay V2.
                // A re-execution would see the key present and return false.
                assertTrue(client.compareAndSet("retry-client", 1L, KEY, null, V1));
                assertArrayEquals(V2, client.get(KEY).orElseThrow());
            }
        }
    }

    @Test
    void minorityCannotCommit() {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            for (ReplicatedServer server : cluster.servers()) {
                if (server != leader) {
                    server.close();
                }
            }
            try (NexusClient client = NexusClient.connect(leader.host(), leader.port())) {
                StatusRuntimeException failure = assertThrows(
                        StatusRuntimeException.class, () -> client.put(KEY, V1));
                assertEquals(Status.Code.UNAVAILABLE, failure.getStatus().getCode());
            }
            assertTrue(leader.isLeader());
        }
    }

    @Test
    void rejoinedFollowerCatchesUpViaSnapshotAfterCompaction() {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            try (NexusClient client = clientOf(leader)) {
                client.put(KEY, V1);
            }
            // Write enough that a snapshot is worth taking, then take one on the leader.
            try (NexusClient client = clientOf(leader)) {
                for (int i = 2; i <= 6; i++) {
                    client.put(new byte[] {(byte) i}, new byte[] {(byte) (i * 10)});
                }
            }
            // All puts returned, so the state machine has applied the committed entries.
            long committed = leader.commitIndex();
            leader.compact(committed);
            // A fresh follower joins on the address of a closed member and must receive the snapshot.
            ReplicatedServer closed = cluster.servers().stream()
                    .filter(server -> server != leader)
                    .findFirst()
                    .orElseThrow();
            String address = closed.host() + ":" + closed.port();
            ReplicatedServer.Peer lost = cluster.peers().stream()
                    .filter(peer -> peer.address().equals(address))
                    .findFirst()
                    .orElseThrow();
            closed.close();
            ReplicatedServer rejoined = ReplicatedServer.create(
                    base.resolve("n-rejoined"), lost.id(), lost.host(), lost.port());
            cluster.servers().add(rejoined);
            rejoined.configurePeers(cluster.peers());
            // The rejoin may have provoked an election; talk to whoever leads now.
            ReplicatedServer currentLeader = awaitLeader(cluster, closed);
            try (NexusClient client = clientOf(currentLeader)) {
                client.put(new byte[] {7}, new byte[] {70});
            }
            long target = currentLeader.commitIndex();
            awaitCommitIndex(rejoined, target);
            // Kill the leader; the surviving nodes elect a leader that has the data.
            currentLeader.close();
            ReplicatedServer newLeader = awaitLeader(cluster, closed, currentLeader);
            assertNotNull(newLeader);
            try (NexusClient client = clientOf(newLeader)) {
                assertArrayEquals(V1, client.get(KEY).orElseThrow());
                assertArrayEquals(new byte[] {20}, client.get(new byte[] {2}).orElseThrow());
                assertArrayEquals(new byte[] {70}, client.get(new byte[] {7}).orElseThrow());
            }
        }
    }

    private NexusClient clientOf(ReplicatedServer server) {
        return NexusClient.connect(server.host(), server.port());
    }

    @Test
    void nodeRestartReopensDurableStateOnSameDirectory() throws Exception {
        try (Cluster cluster = startCluster(3)) {
            ReplicatedServer leader = awaitLeader(cluster);
            try (NexusClient client = clientOf(leader)) {
                client.put(KEY, V1);
            }
            long committed = leader.commitIndex();
            ReplicatedServer follower = cluster.servers().stream()
                    .filter(server -> server != leader)
                    .findFirst()
                    .orElseThrow();
            awaitCommitIndex(follower, committed);
            int id = follower.id();
            String address = follower.host() + ":" + follower.port();
            ReplicatedServer.Peer lost = cluster.peers().stream()
                    .filter(peer -> peer.address().equals(address))
                    .findFirst()
                    .orElseThrow();
            // A restart reuses the same id, address, and data directory.
            follower.close();
            Path directory = base.resolve("n" + id);
            ReplicatedServer restarted =
                    ReplicatedServer.create(directory, id, lost.host(), lost.port());
            cluster.servers().add(restarted);
            restarted.configurePeers(cluster.peers());
            // Durable raft artifacts were written by the pre-restart process and reopen on open.
            Path raftLog = directory.resolve("raft.log");
            Path raftState = directory.resolve("raft.state");
            assertTrue(Files.exists(raftLog), "raft.log must exist after commit");
            assertTrue(Files.size(raftLog) > 16, "raft.log must have header plus entries");
            assertTrue(Files.exists(raftState), "raft.state must exist after elections");
            assertTrue(Files.exists(directory.resolve("kv-dedup.log")), "dedup journal must exist");
            // The rejoined node catches up to the pre-restart commit boundary.
            awaitCommitIndex(restarted, committed);
            // Kill the leader: a node that survived (or restarted) serves the committed value.
            leader.close();
            ReplicatedServer newLeader = awaitLeader(cluster, follower, leader);
            assertNotNull(newLeader);
            try (NexusClient client = clientOf(newLeader)) {
                assertArrayEquals(V1, client.get(KEY).orElseThrow());
                // The restarted node (if it is the leader, or via this leader) can take a new write.
                client.put(new byte[] {9}, new byte[] {90});
                assertArrayEquals(new byte[] {90}, client.get(new byte[] {9}).orElseThrow());
            }
        }
    }

    @Test
    void singleNodeReplicatedServerServesReadsAndWrites() {
        try (Cluster cluster = startCluster(1)) {
            ReplicatedServer sole = cluster.servers().get(0);
            awaitLeader(cluster);
            assertTrue(sole.isLeader());
            try (NexusClient client = NexusClient.connect(sole.host(), sole.port())) {
                client.put(KEY, V1);
                assertArrayEquals(V1, client.get(KEY).orElseThrow());
                assertEquals(1, client.scan(null, null, 10).size());
                assertTrue(client.compareAndSet(KEY, V1, V2));
                assertArrayEquals(V2, client.get(KEY).orElseThrow());
                assertTrue(client.delete(KEY));
                assertTrue(client.get(KEY).isEmpty());
            }
        }
    }
}
