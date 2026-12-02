package io.nexusdb.raft;

/** Outbound delivery for one Raft peer. The simulator owns the network. */
@FunctionalInterface
public interface RaftTransport {

    void send(RaftMessage message);
}
