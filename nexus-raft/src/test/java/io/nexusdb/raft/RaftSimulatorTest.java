package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class RaftSimulatorTest {

    private static final int[] PEERS = {1, 2, 3};

    @Test
    void quietClusterElectsOneLeader() {
        RaftSimulator cluster = new RaftSimulator(1L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertEquals(1, cluster.leaders().size());
        assertEquals(RaftNode.Role.LEADER, leader.role());
    }

    @Test
    void splitVotesEventuallyElectALeader() {
        RaftSimulator cluster = new RaftSimulator(42L, PEERS);
        cluster.node(1).forceElectionTimeout();
        cluster.node(2).forceElectionTimeout();
        cluster.node(3).forceElectionTimeout();
        cluster.tick(1);
        RaftNode leader = cluster.awaitLeader(5_000);
        assertEquals(1, cluster.leaders().size());
        assertTrue(leader.currentTerm() >= 1);
    }

    @Test
    void committedEntrySurvivesLeaderCrash() {
        RaftSimulator cluster = new RaftSimulator(7L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("a", "1")));
        cluster.tick(200);
        assertEquals("1", ((InMemoryMapStateMachine) leader.machine()).get("a").orElseThrow());
        long term = leader.currentTerm();
        cluster.crash(leader.id());
        RaftNode next = cluster.awaitLeader(3_000);
        assertTrue(next.currentTerm() > term);
        cluster.tick(200);
        assertEquals("1", ((InMemoryMapStateMachine) next.machine()).get("a").orElseThrow());
    }

    @Test
    void minorityPartitionCannotCommit() {
        RaftSimulator cluster = new RaftSimulator(9L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        cluster.tick(200); // let the election no-op commit before partitioning
        int leaderId = leader.id();
        for (int peer : PEERS) {
            if (peer != leaderId) {
                cluster.partition(leaderId, peer);
            }
        }
        assertTrue(leader.propose(InMemoryMapStateMachine.put("x", "1")));
        cluster.tick(500);
        assertEquals(1, leader.commitIndex());
        assertTrue(((InMemoryMapStateMachine) leader.machine()).get("x").isEmpty());
    }

    @Test
    void followerWithConflictingSuffixConverges() {
        RaftSimulator cluster = new RaftSimulator(11L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("a", "1")));
        cluster.tick(500);
        for (int peer : PEERS) {
            assertEquals(2, cluster.node(peer).commitIndex(), "seed=" + cluster.seed());
        }
        RaftNode follower = cluster.node(followerId(cluster, leader.id()));
        follower.log().append(new LogEntry(leader.currentTerm() + 5, InMemoryMapStateMachine.put("a", "stale")));
        assertTrue(leader.propose(InMemoryMapStateMachine.put("b", "2")));
        cluster.tick(1_000);
        InMemoryMapStateMachine machine = (InMemoryMapStateMachine) follower.machine();
        assertEquals("1", machine.get("a").orElseThrow(() -> new AssertionError("seed=" + cluster.seed())));
        assertEquals("2", machine.get("b").orElseThrow(() -> new AssertionError("seed=" + cluster.seed())));
        assertEquals(leader.log().lastIndex(), follower.log().lastIndex());
    }

    @Test
    void oldTermEntryIsNotCommittedByReplicationCountAlone() {
        // Figure-8 style: a leader of term 2 replicates an entry but is deposed before a current-term commit.
        RaftSimulator cluster = new RaftSimulator(13L, PEERS);
        RaftNode first = cluster.awaitLeader(2_000);
        assertTrue(first.propose(InMemoryMapStateMachine.put("a", "1")));
        cluster.tick(200);
        int firstId = first.id();
        for (int peer : PEERS) {
            if (peer != firstId) {
                cluster.partition(firstId, peer);
            }
        }
        assertTrue(first.propose(InMemoryMapStateMachine.put("b", "old")));
        cluster.tick(100);
        assertEquals(2, first.commitIndex());
        cluster.crash(firstId);
        cluster.heal();
        RaftNode second = cluster.awaitLeader(3_000);
        assertTrue(second.propose(InMemoryMapStateMachine.put("c", "new")));
        cluster.tick(300);
        assertTrue(second.commitIndex() >= 2);
        assertEquals("1", ((InMemoryMapStateMachine) second.machine()).get("a").orElseThrow());
        assertEquals("new", ((InMemoryMapStateMachine) second.machine()).get("c").orElseThrow());
        // The unreplicated old-term entry from the partitioned leader must not become committed by count alone.
        for (int peer : PEERS) {
            if (peer == firstId) {
                continue;
            }
            assertTrue(((InMemoryMapStateMachine) cluster.node(peer).machine()).get("b").isEmpty());
        }
    }

    @Test
    void duplicateAppendEntriesAreIdempotent() {
        RaftSimulator cluster = new RaftSimulator(15L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("a", "1")));
        cluster.tick(200);
        RaftNode follower = cluster.node(followerId(cluster, leader.id()));
        long index = follower.log().lastIndex();
        RaftMessage.AppendEntries again = new RaftMessage.AppendEntries(
                leader.id(),
                follower.id(),
                leader.currentTerm(),
                index - 1,
                index - 1 == 0 ? 0 : follower.log().termAt(index - 1),
                List.of(follower.log().entryAt(index)),
                leader.commitIndex());
        follower.receive(again, cluster.now());
        follower.receive(again, cluster.now());
        assertEquals(index, follower.log().lastIndex());
        assertEquals("1", ((InMemoryMapStateMachine) follower.machine()).get("a").orElseThrow());
    }

    @Test
    void slowFollowerInstallsASnapshotAndCatchesUp() {
        RaftSimulator cluster = new RaftSimulator(17L, PEERS);
        RaftNode leader = cluster.awaitLeader(2_000);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("a", "1")));
        cluster.tick(200);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("b", "2")));
        cluster.tick(200);
        leader.compact(leader.commitIndex());
        int slow = followerId(cluster, leader.id());
        for (int peer : PEERS) {
            if (peer != leader.id() && peer != slow) {
                // keep one healthy follower
            }
        }
        cluster.partition(leader.id(), slow);
        assertTrue(leader.propose(InMemoryMapStateMachine.put("c", "3")));
        cluster.tick(200);
        cluster.heal();
        cluster.tick(500);
        InMemoryMapStateMachine machine = (InMemoryMapStateMachine) cluster.node(slow).machine();
        assertEquals("1", machine.get("a").orElseThrow());
        assertEquals("2", machine.get("b").orElseThrow());
        assertEquals("3", machine.get("c").orElseThrow());
    }

    private static int followerId(RaftSimulator cluster, int leaderId) {
        for (int peer : PEERS) {
            if (peer != leaderId) {
                return peer;
            }
        }
        throw new IllegalStateException("no follower");
    }
}
