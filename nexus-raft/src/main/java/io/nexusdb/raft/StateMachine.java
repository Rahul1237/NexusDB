package io.nexusdb.raft;

/** Applied Raft commands. Snapshots are opaque bytes owned by the machine. */
public interface StateMachine {

    void apply(long index, byte[] command);

    byte[] snapshot();

    void restore(byte[] snapshot);

    long lastApplied();
}
