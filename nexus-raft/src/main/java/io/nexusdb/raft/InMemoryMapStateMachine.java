package io.nexusdb.raft;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** String map used by the Raft simulator. Commands are {@code put:key=value} or {@code del:key}. */
public final class InMemoryMapStateMachine implements StateMachine {

    private final Map<String, String> data = new LinkedHashMap<>();
    private long lastApplied;

    @Override
    public void apply(long index, byte[] command) {
        if (index <= lastApplied) {
            return;
        }
        if (index != lastApplied + 1) {
            throw new IllegalStateException("applied index jumped from " + lastApplied + " to " + index);
        }
        if (command.length == 0) {
            // Leader no-op: advance the index without touching the map.
            lastApplied = index;
            return;
        }
        String text = new String(command, StandardCharsets.UTF_8);
        if (text.startsWith("put:")) {
            int split = text.indexOf('=', 4);
            if (split < 0) {
                throw new IllegalArgumentException("put command needs key=value");
            }
            data.put(text.substring(4, split), text.substring(split + 1));
        } else if (text.startsWith("del:")) {
            data.remove(text.substring(4));
        } else {
            throw new IllegalArgumentException("unknown command " + text);
        }
        lastApplied = index;
    }

    @Override
    public byte[] snapshot() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeLong(lastApplied);
            out.writeInt(data.size());
            for (Map.Entry<String, String> entry : data.entrySet()) {
                byte[] key = entry.getKey().getBytes(StandardCharsets.UTF_8);
                byte[] value = entry.getValue().getBytes(StandardCharsets.UTF_8);
                out.writeInt(key.length);
                out.write(key);
                out.writeInt(value.length);
                out.write(value);
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public void restore(byte[] snapshot) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(snapshot));
            lastApplied = in.readLong();
            int count = in.readInt();
            data.clear();
            for (int i = 0; i < count; i++) {
                byte[] key = in.readNBytes(in.readInt());
                byte[] value = in.readNBytes(in.readInt());
                data.put(new String(key, StandardCharsets.UTF_8), new String(value, StandardCharsets.UTF_8));
            }
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public long lastApplied() {
        return lastApplied;
    }

    public Optional<String> get(String key) {
        return Optional.ofNullable(data.get(key));
    }

    public Map<String, String> view() {
        return Map.copyOf(data);
    }

    public static byte[] put(String key, String value) {
        return ("put:" + key + "=" + value).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] delete(String key) {
        return ("del:" + key).getBytes(StandardCharsets.UTF_8);
    }
}
