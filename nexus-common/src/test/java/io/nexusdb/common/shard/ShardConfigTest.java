package io.nexusdb.common.shard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShardConfigTest {

    @Test
    void parsesDocumentedFormat() {
        ShardConfig config = ShardConfig.parse(
                "# NexusDB membership\n"
                        + "shard 0: 127.0.0.1:5011 127.0.0.1:5012 127.0.0.1:5013\n"
                        + "\n"
                        + "shard 1: 127.0.0.1:6011 127.0.0.1:6012\n");
        assertEquals(2, config.shardCount());
        assertEquals(0, config.shards().get(0).id());
        assertEquals(3, config.shards().get(0).members().size());
        assertEquals("127.0.0.1", config.shards().get(0).members().get(0).host());
        assertEquals(5011, config.shards().get(0).members().get(0).port());
        assertEquals("127.0.0.1:6012", config.shards().get(1).members().get(1).address());
    }

    @Test
    void readsFromFile(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("shards.conf");
        java.nio.file.Files.writeString(file, "shard 7: 10.0.0.1:50051\n");
        ShardConfig config = ShardConfig.read(file);
        assertEquals(1, config.shardCount());
        assertEquals(7, config.shards().get(0).id());
    }

    @Test
    void rejectsMalformedLines() {
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("not a shard line\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard x: 127.0.0.1:9\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard 0: 127.0.0.1\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard 0: 127.0.0.1:abc\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard 0:\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("# nothing here\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard 0: 127.0.0.1:9\nshard 0: 127.0.0.1:8\n"));
        assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse("shard 0: 127.0.0.1:0\n"));
        IllegalArgumentException lineNumber = assertThrows(
                IllegalArgumentException.class, () -> ShardConfig.parse("shard 0: 127.0.0.1:9\ngarbage\n"));
        assertTrue(lineNumber.getMessage().contains("line 2"));
    }
}
