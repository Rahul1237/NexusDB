package io.nexusdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Group commit: a leader batches fsyncs. Proposals are written eagerly but
 * forced at most once per tick (or once per {@link RaftNode#MAX_BATCH_ENTRIES}
 * entries), instead of once per entry. Commit still needs a majority (here,
 * one node), which the ticks advance. Follower AppendEntries accept a whole
 * suffix and force once before responding (see {@link FileRaftLogTest}).
 */
class GroupCommitTest {

    @TempDir
    Path directory;

    @Test
    void proposalsAreForcedOncePerTickNotOncePerEntry() throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            InMemoryMapStateMachine machine = new InMemoryMapStateMachine();
            RaftNode node = new RaftNode(1, new int[] {1}, log, machine, message -> {
            }, 7L);
            // The no-op flush runs once establishing the node; ticking until
            // it becomes leader is enough here (single node self-elects).
            node.tick(500);
            assertEquals(RaftNode.Role.LEADER, node.role());
            long baseline = log.forceCount();
            assertTrue(node.propose(InMemoryMapStateMachine.put("a", "1")));
            assertTrue(node.propose(InMemoryMapStateMachine.put("b", "2")));
            assertTrue(node.propose(InMemoryMapStateMachine.put("c", "3")));
            assertEquals(baseline, log.forceCount());
            node.tick(501);
            assertEquals(baseline + 1, log.forceCount());
            assertEquals("1", machine.get("a").orElseThrow());
            assertEquals("2", machine.get("b").orElseThrow());
            assertEquals("3", machine.get("c").orElseThrow());
            // Three proposals shared one force (the tick flush).
        }
    }

    @Test
    void batchCapFlushesWithoutWaitingForATick() throws Exception {
        try (FileRaftLog log = new FileRaftLog(directory)) {
            InMemoryMapStateMachine machine = new InMemoryMapStateMachine();
            RaftNode node = new RaftNode(1, new int[] {1}, log, machine, message -> {
            }, 7L);
            node.tick(500);
            long baseline = log.forceCount();
            for (int i = 0; i < RaftNode.MAX_BATCH_ENTRIES; i++) {
                assertTrue(node.propose(InMemoryMapStateMachine.put("k" + i, "v")));
            }
            // The cap triggered a force synchronously, no tick needed.
            assertEquals(baseline + 1, log.forceCount());
            node.tick(501);
            // The batch is fully flushed; the tick does not force again.
            assertEquals(baseline + 1, log.forceCount());
        }
    }
}
