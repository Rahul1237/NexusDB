package io.nexusdb.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.nexusdb.client.NexusClient;
import io.nexusdb.client.ShardedClient;
import io.nexusdb.common.shard.ShardConfig;
import io.nexusdb.server.ReplicatedServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two shards, each an independent three-node Raft group. The {@link
 * ShardedClient} routes by key; losing quorum in one shard does not affect
 * the other.
 */
class ShardedClusterTest {

    @TempDir
    Path base;

    private record Cluster(List<ReplicatedServer> servers, List<ReplicatedServer.Peer> peers) implements AutoCloseable {
        @Override
        public void close() {
            for (ReplicatedServer server : servers) {
                server.close();
            }
        }
    }

    private record Topology(
            List<Cluster> shards, ShardConfig config, List<ReplicatedServer.Peer> shard0Peers, List<ReplicatedServer.Peer> shard1Peers)
            implements AutoCloseable {
        @Override
        public void close() {
            for (Cluster shard : shards) {
                shard.close();
            }
        }
    }

    private Cluster startCluster(String name, int firstId) {
        List<ReplicatedServer> servers = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            servers.add(ReplicatedServer.create(
                    base.resolve(name + "-" + i), firstId + i, ReplicatedServer.DEFAULT_HOST, 0));
        }
        List<ReplicatedServer.Peer> peers = new ArrayList<>();
        for (int i = 0; i < servers.size(); i++) {
            peers.add(new ReplicatedServer.Peer(firstId + i, servers.get(i).host(), servers.get(i).port()));
        }
        for (ReplicatedServer server : servers) {
            server.configurePeers(peers);
        }
        return new Cluster(servers, peers);
    }

    private Topology startTwoShards() {
        Cluster shard0 = startCluster("s0", 1);
        Cluster shard1 = startCluster("s1", 4);
        StringBuilder text = new StringBuilder();
        text.append("shard 0:");
        for (ReplicatedServer.Peer peer : shard0.peers()) {
            text.append(' ').append(peer.address());
        }
        text.append('\n');
        text.append("shard 1:");
        for (ReplicatedServer.Peer peer : shard1.peers()) {
            text.append(' ').append(peer.address());
        }
        text.append('\n');
        return new Topology(
                List.of(shard0, shard1), ShardConfig.parse(text.toString()), shard0.peers(), shard1.peers());
    }

    private static ReplicatedServer awaitLeader(Cluster cluster, ReplicatedServer... excluded) {
        java.util.Set<ReplicatedServer> skip = java.util.Set.of(excluded);
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            for (ReplicatedServer server : cluster.servers()) {
                if (!skip.contains(server) && server.isLeader()) {
                    return server;
                }
            }
            sleep(25);
        }
        throw new AssertionError("no leader elected in 20s");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted");
        }
    }

    private static byte[] keyFor(ShardedClient client, int shard) {
        for (int i = 0; ; i++) {
            byte[] key = ("shard-probe-" + i).getBytes(StandardCharsets.UTF_8);
            if (client.shardOf(key) == shard) {
                return key;
            }
        }
    }

    @Test
    void routesWritesToBothShardsAndScansAcrossThem() {
        try (Topology topology = startTwoShards();
                ShardedClient client = new ShardedClient(topology.config())) {
            awaitLeader(topology.shards().get(0));
            awaitLeader(topology.shards().get(1));
            byte[] key0 = keyFor(client, 0);
            byte[] key1 = keyFor(client, 1);
            client.put(key0, new byte[] {10});
            client.put(key1, new byte[] {20});
            assertArrayEquals(new byte[] {10}, client.get(key0).orElseThrow());
            assertArrayEquals(new byte[] {20}, client.get(key1).orElseThrow());
            List<NexusClient.Entry> all = client.scan(null, null, 10);
            assertEquals(2, all.size());
            // The merge is in unsigned key order: sort the two probe keys and compare.
            java.util.List<byte[]> expected = new java.util.ArrayList<>(List.of(key0, key1));
            expected.sort(java.util.Arrays::compareUnsigned);
            assertArrayEquals(expected.get(0), all.get(0).key());
            assertArrayEquals(expected.get(1), all.get(1).key());
        }
    }

    @Test
    void shardQuorumLossIsIsolatedFromTheOtherShard() {
        try (Topology topology = startTwoShards();
                ShardedClient client = new ShardedClient(topology.config())) {
            Cluster shard0 = topology.shards().get(0);
            ReplicatedServer leader0 = awaitLeader(shard0);
            awaitLeader(topology.shards().get(1));
            byte[] key0 = keyFor(client, 0);
            byte[] key1 = keyFor(client, 1);
            client.put(key0, new byte[] {10});
            client.put(key1, new byte[] {20});
            // Kill quorum of shard 0: leader and one follower.
            leader0.close();
            shard0.servers().stream().filter(server -> server != leader0).findFirst().orElseThrow().close();
            StatusRuntimeException failure = assertThrows(
                    StatusRuntimeException.class, () -> client.put(key0, new byte[] {11}));
            assertEquals(Status.Code.UNAVAILABLE, failure.getStatus().getCode());
            // Shard 1 still has quorum.
            client.put(key1, new byte[] {21});
            assertArrayEquals(new byte[] {21}, client.get(key1).orElseThrow());
        }
    }
}
