package io.nexusdb.server;

import com.sun.net.httpserver.HttpServer;
import io.nexusdb.common.NexusDbException;
import io.nexusdb.common.metrics.MetricsRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Serves a {@link MetricsRegistry} at {@code /metrics} in Prometheus text
 * format. Uses the JDK built-in HTTP server, so it adds no dependency.
 */
final class MetricsHttpServer implements AutoCloseable {

    private final HttpServer server;
    private final MetricsRegistry registry;

    MetricsHttpServer(MetricsRegistry registry, String host, int port) {
        this.registry = Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(host, "host");
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be 0 to 65535");
        }
        try {
            server = HttpServer.create(new InetSocketAddress(host, port), 0);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to start the metrics server on " + host + ":" + port, failure);
        }
        server.createContext("/metrics", exchange -> {
            byte[] body = this.registry.toPrometheusText().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.setExecutor(
                java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "nexus-metrics");
                    thread.setDaemon(true);
                    return thread;
                }));
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
