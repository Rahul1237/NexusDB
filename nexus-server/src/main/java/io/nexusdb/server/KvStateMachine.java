package io.nexusdb.server;

import io.nexusdb.common.CorruptionException;
import io.nexusdb.raft.StateMachine;
import io.nexusdb.storage.btree.BplusTree;
import io.nexusdb.storage.engine.LocalEngine;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Applies committed Raft commands to one {@link LocalEngine}. Duplicate {@code client_id}/{@code request_id}
 * pairs inside the window are not applied twice. The remembered result is the snapshot of the last
 * {@code window} results in arrival order. A retry after eviction can execute again.
 *
 * <p>Snapshots are logical: every key/value pair plus the dedup window. Restore replaces the engine.
 */
public final class KvStateMachine implements StateMachine, AutoCloseable {

    public static final int DEFAULT_WINDOW = 1024;

    private final LocalEngine engine;
    private final int window;
    private final Map<String, byte[]> results = new LinkedHashMap<>();
    private long lastApplied;
    private final DedupJournal journal;

    public KvStateMachine(LocalEngine engine) {
        this(engine, DEFAULT_WINDOW);
    }

    public KvStateMachine(LocalEngine engine, int window) {
        this(engine, window, null);
    }

    /**
     * With a non-null {@code journalFile} the apply cursor and the dedup window
     * are journaled to disk (see {@link DedupJournal}) and replayed on open.
     * Used by {@link ReplicatedServer}; tests leave it null.
     */
    public KvStateMachine(LocalEngine engine, int window, Path journalFile) {
        this.engine = Objects.requireNonNull(engine, "engine");
        if (window < 1) {
            throw new IllegalArgumentException("window must be >= 1");
        }
        this.window = window;
        if (journalFile == null) {
            this.journal = null;
        } else {
            this.journal = DedupJournal.open(journalFile, window);
            DedupJournal.Replay replay = journal.replay();
            this.lastApplied = replay.lastApplied();
            this.results.putAll(replay.results());
        }
    }

    @Override
    public synchronized void apply(long index, byte[] command) {
        if (index <= lastApplied) {
            return;
        }
        if (index != lastApplied + 1) {
            throw new IllegalStateException("applied index jumped from " + lastApplied + " to " + index);
        }
        if (command.length == 0) {
            // Leader no-op: advance the index without touching the map.
            lastApplied = index;
            journalAppend(index, null, null);
            return;
        }
        ReplicatedCommand decoded = ReplicatedCommand.decode(command);
        String key = decoded.dedupKey();
        if (!results.containsKey(key)) {
            byte[] result;
            switch (decoded.op()) {
                case PUT -> {
                    engine.put(decoded.key(), decoded.update());
                    result = new byte[0];
                }
                case DELETE -> {
                    boolean removed = engine.delete(decoded.key());
                    result = new byte[] {(byte) (removed ? 1 : 0)};
                }
                case CAS -> {
                    boolean applied = engine.compareAndSet(decoded.key(), decoded.expected(), decoded.update());
                    result = new byte[] {(byte) (applied ? 1 : 0)};
                }
                default -> throw new IllegalStateException("unknown op");
            }
            results.put(key, result);
            while (results.size() > window) {
                String eldest = results.keySet().iterator().next();
                results.remove(eldest);
            }
        }
        lastApplied = index;
        journalAppend(index, key, results.get(key));
    }

    @Override
    public synchronized byte[] snapshot() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeLong(lastApplied);
            List<BplusTree.Entry> entries = engine.scan(null, null, Integer.MAX_VALUE);
            out.writeInt(entries.size());
            for (BplusTree.Entry entry : entries) {
                writeBytes(out, entry.key());
                writeBytes(out, entry.value());
            }
            out.writeInt(results.size());
            for (Map.Entry<String, byte[]> result : results.entrySet()) {
                writeBytes(out, result.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                writeBytes(out, result.getValue());
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public synchronized void restore(byte[] snapshot) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(snapshot));
            long applied = in.readLong();
            int entryCount = in.readInt();
            Map<byte[], byte[]> entries = new LinkedHashMap<>();
            for (int i = 0; i < entryCount; i++) {
                entries.put(readBytes(in), readBytes(in));
            }
            int resultCount = in.readInt();
            Map<String, byte[]> restored = new LinkedHashMap<>();
            for (int i = 0; i < resultCount; i++) {
                String key = new String(readBytes(in), java.nio.charset.StandardCharsets.UTF_8);
                restored.put(key, readBytes(in));
            }
            for (BplusTree.Entry current : engine.scan(null, null, Integer.MAX_VALUE)) {
                engine.delete(current.key());
            }
            for (Map.Entry<byte[], byte[]> entry : entries.entrySet()) {
                engine.put(entry.getKey(), entry.getValue());
            }
            results.clear();
            results.putAll(restored);
            lastApplied = applied;
            if (journal != null) {
                journal.rewriteFrom(lastApplied, results);
            }
        } catch (IOException failure) {
            throw new CorruptionException("snapshot is truncated: " + failure.getMessage());
        }
    }

    @Override
    public synchronized long lastApplied() {
        return lastApplied;
    }

    public synchronized Optional<byte[]> resultFor(String clientId, long requestId) {
        byte[] result = results.get(clientId + "\u0000" + requestId);
        return result == null ? Optional.empty() : Optional.of(result.clone());
    }

    public synchronized int dedupSize() {
        return results.size();
    }

    /** Flushes and closes the dedup journal (no-op when journaling is off). */
    @Override
    public void close() throws IOException {
        if (journal != null) {
            journal.close();
        }
    }

    private void journalAppend(long index, String dedupKey, byte[] result) {
        if (journal == null) {
            return;
        }
        journal.append(index, dedupKey, result);
        if (journal.shouldCompact()) {
            journal.rewriteFrom(lastApplied, results);
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        return in.readNBytes(in.readInt());
    }
}
