package io.nexusdb.raft;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Single-threaded Raft cluster with a virtual clock. Messages can be delayed, dropped, and
 * blocked by a partition. Failed tests should print {@link #seed()}.
 */
public final class RaftSimulator {

    private final long seed;
    private long nextEventId;
    private final List<Scheduled> queue = new ArrayList<>();
    private final Map<Integer, RaftNode> nodes = new HashMap<>();
    private final Set<Partition> partitions = new HashSet<>();
    private long now;
    private long messageDelayMs;

    public RaftSimulator(long seed, int[] peerIds) {
        this.seed = seed;
        for (int id : peerIds) {
            RaftNode node = new RaftNode(
                    id,
                    peerIds,
                    new InMemoryRaftLog(),
                    new InMemoryMapStateMachine(),
                    this::enqueue,
                    seed);
            nodes.put(id, node);
        }
    }

    public long seed() {
        return seed;
    }

    public long now() {
        return now;
    }

    public RaftNode node(int id) {
        return Objects.requireNonNull(nodes.get(id), "missing node " + id);
    }

    public void setMessageDelayMs(long messageDelayMs) {
        this.messageDelayMs = messageDelayMs;
    }

    public void partition(int left, int right) {
        partitions.add(new Partition(Math.min(left, right), Math.max(left, right)));
    }

    public void heal() {
        partitions.clear();
    }

    public void crash(int id) {
        nodes.remove(id);
    }

    public void tick(long millis) {
        long target = now + millis;
        while (now < target) {
            now++;
            drain();
            for (RaftNode node : List.copyOf(nodes.values())) {
                node.tick(now);
            }
            drain();
        }
    }

    public void drain() {
        while (!queue.isEmpty() && queue.get(0).at <= now) {
            Scheduled event = queue.remove(0);
            event.action.run();
        }
    }

    public RaftNode awaitLeader(long deadlineMs) {
        while (now < deadlineMs) {
            if (leaders().size() == 1) {
                return leaders().get(0);
            }
            tick(1);
        }
        throw new AssertionError("no single leader before " + deadlineMs + " ms; seed=" + seed + " leaders=" + leaders());
    }

    public List<RaftNode> leaders() {
        List<RaftNode> found = new ArrayList<>();
        for (RaftNode node : nodes.values()) {
            if (node.role() == RaftNode.Role.LEADER) {
                found.add(node);
            }
        }
        return found;
    }

    private void enqueue(RaftMessage message) {
        if (partitioned(message.from(), message.to()) || !nodes.containsKey(message.to())) {
            return;
        }
        schedule(now + messageDelayMs, () -> {
            RaftNode target = nodes.get(message.to());
            if (target != null) {
                target.receive(message, now);
            }
        });
    }

    private boolean partitioned(int from, int to) {
        return partitions.contains(new Partition(Math.min(from, to), Math.max(from, to)));
    }

    private void schedule(long at, Runnable action) {
        queue.add(new Scheduled(at, nextEventId++, action));
        queue.sort(Comparator.comparingLong((Scheduled event) -> event.at).thenComparingLong(event -> event.id));
    }

    private record Scheduled(long at, long id, Runnable action) {
    }

    private record Partition(int a, int b) {
    }
}
