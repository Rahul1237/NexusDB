package io.nexusdb.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.nexusdb.common.CorruptionException;
import org.junit.jupiter.api.Test;

class ReplicatedCommandTest {

    @Test
    void putRoundTrip() {
        ReplicatedCommand command = ReplicatedCommand.put("client", 7L, new byte[] {1, 2}, new byte[] {3, 4});
        ReplicatedCommand decoded = ReplicatedCommand.decode(command.encode());
        assertEquals(command, decoded);
        assertEquals(ReplicatedCommand.Op.PUT, decoded.op());
        assertEquals("client", decoded.clientId());
        assertEquals(7L, decoded.requestId());
        assertArrayEquals(new byte[] {1, 2}, decoded.key());
        assertNull(decoded.expected());
        assertArrayEquals(new byte[] {3, 4}, decoded.update());
    }

    @Test
    void deleteRoundTrip() {
        ReplicatedCommand command = ReplicatedCommand.delete("client", 8L, new byte[] {9});
        ReplicatedCommand decoded = ReplicatedCommand.decode(command.encode());
        assertEquals(command, decoded);
        assertNull(decoded.expected());
        assertNull(decoded.update());
    }

    @Test
    void casRoundTripWithAbsentExpected() {
        ReplicatedCommand command = ReplicatedCommand.cas("client", 9L, new byte[] {1}, null, new byte[] {5});
        ReplicatedCommand decoded = ReplicatedCommand.decode(command.encode());
        assertEquals(command, decoded);
        assertNull(decoded.expected());
        assertArrayEquals(new byte[] {5}, decoded.update());
    }

    @Test
    void casRoundTripWithDeleteUpdate() {
        ReplicatedCommand command = ReplicatedCommand.cas("client", 10L, new byte[] {1}, new byte[] {2}, null);
        ReplicatedCommand decoded = ReplicatedCommand.decode(command.encode());
        assertEquals(command, decoded);
        assertArrayEquals(new byte[] {2}, decoded.expected());
        assertNull(decoded.update());
    }

    @Test
    void trailingBytesAreCorruption() {
        byte[] encoded = ReplicatedCommand.put("client", 1L, new byte[] {1}, new byte[] {2}).encode();
        byte[] withTrailing = new byte[encoded.length + 1];
        System.arraycopy(encoded, 0, withTrailing, 0, encoded.length);
        assertThrows(CorruptionException.class, () -> ReplicatedCommand.decode(withTrailing));
    }

    @Test
    void truncatedCommandIsCorruption() {
        byte[] encoded = ReplicatedCommand.put("client", 1L, new byte[] {1}, new byte[] {2}).encode();
        assertThrows(CorruptionException.class, () -> ReplicatedCommand.decode(new byte[encoded.length - 1]));
    }
}
