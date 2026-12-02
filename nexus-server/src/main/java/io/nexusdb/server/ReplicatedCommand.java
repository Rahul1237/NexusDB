package io.nexusdb.server;

import io.nexusdb.common.CorruptionException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * One replicated mutation as stored in a Raft log entry.
 * {@code update} holds the value for PUT, or the CAS update (null means delete).
 * {@code expected} is only for CAS (null means the key must be absent).
 */
public record ReplicatedCommand(Op op, String clientId, long requestId, byte[] key, byte[] expected, byte[] update) {

    public enum Op {
        PUT,
        DELETE,
        CAS
    }

    public ReplicatedCommand {
        Objects.requireNonNull(op, "op");
        Objects.requireNonNull(clientId, "clientId");
        key = key.clone();
        expected = expected == null ? null : expected.clone();
        update = update == null ? null : update.clone();
    }

    public static ReplicatedCommand put(String clientId, long requestId, byte[] key, byte[] value) {
        return new ReplicatedCommand(Op.PUT, clientId, requestId, key, null, value);
    }

    public static ReplicatedCommand delete(String clientId, long requestId, byte[] key) {
        return new ReplicatedCommand(Op.DELETE, clientId, requestId, key, null, null);
    }

    public static ReplicatedCommand cas(String clientId, long requestId, byte[] key, byte[] expected, byte[] update) {
        return new ReplicatedCommand(Op.CAS, clientId, requestId, key, expected, update);
    }

    public String dedupKey() {
        return clientId + "\u0000" + requestId;
    }

    public byte[] encode() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(op.ordinal());
            writeBytes(out, clientId.getBytes(StandardCharsets.UTF_8));
            out.writeLong(requestId);
            writeBytes(out, key);
            writeNullable(out, expected);
            writeNullable(out, update);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public static ReplicatedCommand decode(byte[] data) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            Op op = Op.values()[in.readUnsignedByte()];
            String clientId = new String(readBytes(in), StandardCharsets.UTF_8);
            long requestId = in.readLong();
            byte[] key = readBytes(in);
            byte[] expected = readNullable(in);
            byte[] update = readNullable(in);
            if (in.read() != -1) {
                throw new CorruptionException("replicated command has trailing bytes");
            }
            return new ReplicatedCommand(op, clientId, requestId, key, expected, update);
        } catch (IOException failure) {
            throw new CorruptionException("replicated command is truncated: " + failure.getMessage());
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ReplicatedCommand that)) {
            return false;
        }
        return op == that.op
                && clientId.equals(that.clientId)
                && requestId == that.requestId
                && Arrays.equals(key, that.key)
                && Arrays.equals(expected, that.expected)
                && Arrays.equals(update, that.update);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(op, clientId, requestId);
        result = 31 * result + Arrays.hashCode(key);
        result = 31 * result + Arrays.hashCode(expected);
        result = 31 * result + Arrays.hashCode(update);
        return result;
    }

    private static void writeBytes(DataOutputStream out, byte[] data) throws IOException {
        out.writeInt(data.length);
        out.write(data);
    }

    private static void writeNullable(DataOutputStream out, byte[] data) throws IOException {
        out.writeBoolean(data != null);
        if (data != null) {
            writeBytes(out, data);
        }
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        return in.readNBytes(in.readInt());
    }

    private static byte[] readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? readBytes(in) : null;
    }
}
