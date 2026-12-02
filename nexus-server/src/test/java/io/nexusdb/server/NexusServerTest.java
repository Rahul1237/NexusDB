package io.nexusdb.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.nexusdb.client.NexusClient;
import io.nexusdb.storage.btree.BplusTree;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NexusServerTest {

    @TempDir
    Path directory;

    @Test
    void putGetDeleteCasAndScanRoundTrip() {
        try (NexusServer server = NexusServer.create(directory);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            assertEquals(NexusServer.DEFAULT_HOST, server.host());
            client.put(new byte[] {1}, new byte[] {2});
            assertArrayEquals(new byte[] {2}, client.get(new byte[] {1}).orElseThrow());
            assertTrue(client.compareAndSet(new byte[] {1}, new byte[] {2}, new byte[] {3}));
            assertFalse(client.compareAndSet(new byte[] {1}, new byte[] {2}, new byte[] {9}));
            assertTrue(client.compareAndSet(new byte[] {4}, null, new byte[0]));
            assertArrayEquals(new byte[0], client.get(new byte[] {4}).orElseThrow());
            List<NexusClient.Entry> entries = client.scan(null, null, 10);
            assertEquals(2, entries.size());
            assertTrue(client.delete(new byte[] {1}));
            assertTrue(client.get(new byte[] {1}).isEmpty());
        }
    }

    @Test
    void oversizedKeyIsInvalidArgument() {
        try (NexusServer server = NexusServer.create(directory);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            StatusRuntimeException failure = assertThrows(
                    StatusRuntimeException.class,
                    () -> client.put(new byte[BplusTree.MAX_KEY_LENGTH + 1], new byte[] {1}));
            assertEquals(Status.Code.INVALID_ARGUMENT, failure.getStatus().getCode());
        }
    }

    @Test
    void reopenServesTheForcedPut() {
        try (NexusServer server = NexusServer.create(directory);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            client.put(new byte[] {1}, new byte[] {9});
        }
        try (NexusServer server = NexusServer.create(directory);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            assertArrayEquals(new byte[] {9}, client.get(new byte[] {1}).orElseThrow());
        }
    }
}
