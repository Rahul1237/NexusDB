package io.nexusdb.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.client.NexusClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsEndpointTest {

    @TempDir
    Path directory;

    @Test
    void exposesCountsAtMetricsEndpoint() throws Exception {
        try (NexusServer server = NexusServer.create(directory);
                NexusClient client = NexusClient.connect(server.host(), server.port())) {
            assertEquals(-1, server.metricsPort());
            int metricsPort = server.startMetrics(0);
            assertTrue(metricsPort > 0);
            assertEquals(metricsPort, server.startMetrics(0));
            client.put(new byte[] {1}, new byte[] {2});
            client.put(new byte[] {3}, new byte[] {4});
            client.get(new byte[] {1});
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + metricsPort + "/metrics"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            String body = response.body();
            assertTrue(body.contains("# TYPE kv_put_total counter"), body);
            assertTrue(body.contains("kv_put_total 2"), body);
            assertTrue(body.contains("kv_get_total 1"), body);
        }
    }
}
