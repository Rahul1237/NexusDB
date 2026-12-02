package io.nexusdb.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.common.shard.ShardConfig;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ShardedClientTest {

    @Test
    void routesByRingPosition() {
        ShardConfig config = ShardConfig.parse(
                "shard 0: 127.0.0.1:1\n" + "shard 1: 127.0.0.1:2\n" + "shard 2: 127.0.0.1:3\n");
        ShardedClient client = new ShardedClient(config);
        byte[] key = "some-key".getBytes(StandardCharsets.UTF_8);
        int first = client.shardOf(key);
        assertEquals(first, client.shardOf(key));
        assertTrue(first >= 0 && first <= 2);
    }

    @Test
    void scanRejectsNegativeLimit() {
        ShardConfig config = ShardConfig.parse("shard 0: 127.0.0.1:1\n");
        ShardedClient client = new ShardedClient(config);
        assertThrows(IllegalArgumentException.class, () -> client.scan(null, null, -1));
    }

    @Test
    void unsignedComparisonMatchesBTreeOrder() {
        List<byte[]> keys = List.of(
                new byte[] {0},
                new byte[] {0, 0},
                new byte[] {1},
                new byte[] {(byte) 0x7f},
                new byte[] {(byte) 0x80},
                new byte[] {(byte) 0xff});
        for (int i = 0; i + 1 < keys.size(); i++) {
            assertTrue(
                    ShardedClient.compareUnsigned(keys.get(i), keys.get(i + 1)) < 0,
                    "order at " + i);
        }
    }

    @Test
    void closedClientRejectsCalls() {
        ShardConfig config = ShardConfig.parse("shard 0: 127.0.0.1:1\n");
        ShardedClient client = new ShardedClient(config);
        client.close();
        assertThrows(IllegalStateException.class, () -> client.get(new byte[] {1}));
    }
}
