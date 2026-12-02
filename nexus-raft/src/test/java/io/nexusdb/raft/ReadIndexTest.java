package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

/**
 * ReadIndex confirmation: a leader may serve reads only while a majority
 * keeps acknowledging it. A partitioned (stale) leader must fail
 * confirmation instead of serving the value it last applied.
 */
class ReadIndexTest {

    private static final int[] PEERS = {1, 2, 3};

    @Test
    void majorityConfirmationSucceeds() {
        RaftSimulator cluster = new RaftSimulator(5L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("k", "1")));
        tickUntilApplied(cluster, leader, leader.log().lastIndex());

        CompletableFuture<Boolean> confirmation = leader.confirmLeadership(1_000);
        cluster.tick(200);
        assertTrue(confirmation.isDone());
        assertTrue(confirmation.getNow(null));
    }

    @Test
    void partitionedLeaderFailsAndItsValueIsStale() {
        RaftSimulator cluster = new RaftSimulator(3L, PEERS);
        RaftNode oldLeader = cluster.awaitLeader(2_000);
        assertTrue(oldLeader.propose(InMemoryMapStateMachine.put("k", "1")));
        tickUntilApplied(cluster, oldLeader, oldLeader.log().lastIndex());
        int oldLeaderId = oldLeader.id();
        for (int peer : PEERS) {
            if (peer != oldLeaderId) {
                cluster.partition(oldLeaderId, peer);
            }
        }

        // The majority side elects a new leader and commits a newer value.
        // The old leader stays LEADER on its side (leaders do not step down
        // on partition), so find the other leader by id instead.
        cluster.tick(2_000);
        RaftNode newLeader = cluster.leaders().stream()
                .filter(node -> node.id() != oldLeaderId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("majority side did not elect; seed=" + cluster.seed()));
        assertTrue(newLeader.propose(InMemoryMapStateMachine.put("k", "2")));
        tickUntilApplied(cluster, newLeader, newLeader.log().lastIndex());

        // The old leader is stale: without partition awareness it would
        // still serve "1" — and with ReadIndex its confirmation fails.
        assertEquals("1", machine(oldLeader).get("k").orElseThrow());
        assertEquals("2", machine(newLeader).get("k").orElseThrow());

        CompletableFuture<Boolean> stale = oldLeader.confirmLeadership(300);
        cluster.tick(500);
        assertTrue(stale.isDone());
        assertFalse(stale.getNow(null));

        CompletableFuture<Boolean> fresh = newLeader.confirmLeadership(1_000);
        cluster.tick(200);
        assertTrue(fresh.isDone());
        assertTrue(fresh.getNow(null));
    }

    @Test
    void followerConfirmationIsImmediatelyFalse() {
        RaftSimulator cluster = new RaftSimulator(7L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        RaftNode follower = cluster.node(leader.id() == PEERS[0] ? PEERS[1] : PEERS[0]);
        CompletableFuture<Boolean> confirmation = follower.confirmLeadership(500);
        assertTrue(confirmation.isDone());
        assertFalse(confirmation.getNow(null));
    }

    @Test
    void singleNodeConfirmsImmediately() {
        RaftNode node =
                new RaftNode(7, new int[] {7}, new InMemoryRaftLog(), new InMemoryMapStateMachine(), message -> {
                });
        node.tick(0);
        node.forceElectionTimeout();
        node.tick(1);
        assertEquals(RaftNode.Role.LEADER, node.role());
        assertTrue(node.propose(InMemoryMapStateMachine.put("a", "1")));
        node.tick(2);

        CompletableFuture<Boolean> confirmation = node.confirmLeadership(1_000);
        assertTrue(confirmation.isDone());
        assertTrue(confirmation.getNow(null));
    }

    private static void tickUntilApplied(RaftSimulator cluster, RaftNode node, long index) {
        long guard = cluster.now() + 5_000;
        while (node.lastApplied() < index) {
            if (cluster.now() >= guard) {
                throw new AssertionError("node " + node.id() + " never applied index " + index + " (seed=" + cluster.seed() + ")");
            }
            cluster.tick(1);
        }
    }

    private static InMemoryMapStateMachine machine(RaftNode node) {
        return (InMemoryMapStateMachine) node.machine();
    }
}
