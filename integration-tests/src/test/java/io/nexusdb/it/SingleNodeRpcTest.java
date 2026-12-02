package io.nexusdb.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.nexusdb.client.NexusClient;
import io.nexusdb.server.NexusServer;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SingleNodeRpcTest {

    @TempDir
    Path directory;

    @Test
    void clientTalksToAFreshServer() {
        try (NexusServer server = NexusServer.create(directory, NexusServer.DEFAULT_HOST, 0);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            client.put(new byte[] {7}, new byte[] {8});
            assertArrayEquals(new byte[] {8}, client.get(new byte[] {7}).orElseThrow());
            assertEquals(1, client.scan(null, null, 10).size());
        }
    }
}
