package io.nexusdb.server;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.channel.nio.NioEventLoopGroup;
import io.grpc.netty.shaded.io.netty.channel.socket.nio.NioServerSocketChannel;
import io.nexusdb.common.NexusDbException;
import io.nexusdb.common.metrics.MetricsRegistry;
import io.nexusdb.storage.engine.LocalEngine;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Single-node process that serves {@code NexusKv} over one local engine.
 * The default bind address is {@code 127.0.0.1}. There is no authentication.
 */
public final class NexusServer implements AutoCloseable {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_MAX_INBOUND_MESSAGE_BYTES = 4 * 1024 * 1024;

    private final LocalEngine engine;
    private final Server server;
    private final NioEventLoopGroup boss;
    private final NioEventLoopGroup worker;
    private final boolean ownsEngine;
    private final String host;
    private final MetricsRegistry metrics;
    private MetricsHttpServer metricsHttp;

    private NexusServer(
            LocalEngine engine,
            Server server,
            NioEventLoopGroup boss,
            NioEventLoopGroup worker,
            boolean ownsEngine,
            String host,
            MetricsRegistry metrics) {
        this.engine = engine;
        this.server = server;
        this.boss = boss;
        this.worker = worker;
        this.ownsEngine = ownsEngine;
        this.host = host;
        this.metrics = metrics;
    }

    public static NexusServer create(Path directory) {
        return create(directory, DEFAULT_HOST, 0);
    }

    public static NexusServer create(Path directory, String host, int port) {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(host, "host");
        try {
            Files.createDirectories(directory);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to create data directory " + directory, failure);
        }
        boolean created = !Files.exists(directory.resolve("pages.db"));
        LocalEngine engine = created ? LocalEngine.create(directory) : LocalEngine.open(directory);
        try {
            return start(engine, host, port, true);
        } catch (RuntimeException failure) {
            engine.close();
            throw failure;
        }
    }

    public static NexusServer start(LocalEngine engine, String host, int port) {
        return start(engine, host, port, false);
    }

    private static NexusServer start(LocalEngine engine, String host, int port, boolean ownsEngine) {
        Objects.requireNonNull(engine, "engine");
        Objects.requireNonNull(host, "host");
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be 0 to 65535");
        }
        NioEventLoopGroup boss = new NioEventLoopGroup(1);
        NioEventLoopGroup worker = new NioEventLoopGroup();
        MetricsRegistry metrics = new MetricsRegistry();
        try {
            Server server = NettyServerBuilder.forAddress(new InetSocketAddress(host, port))
                    .channelType(NioServerSocketChannel.class)
                    .bossEventLoopGroup(boss)
                    .workerEventLoopGroup(worker)
                    .maxInboundMessageSize(DEFAULT_MAX_INBOUND_MESSAGE_BYTES)
                    .addService(new NexusKvService(engine, metrics))
                    .build()
                    .start();
            return new NexusServer(engine, server, boss, worker, ownsEngine, host, metrics);
        } catch (IOException failure) {
            boss.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            worker.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            throw new NexusDbException("Failed to start the server on " + host + ":" + port, failure);
        }
    }

    public String host() {
        return host;
    }

    public int port() {
        return server.getPort();
    }

    public InetSocketAddress address() {
        return new InetSocketAddress(host, port());
    }

    /** The metrics registry this server increments. */
    public MetricsRegistry metrics() {
        return metrics;
    }

    /**
     * Starts the {@code /metrics} endpoint on {@code metricsPort} (0 picks
     * an ephemeral port) and returns the bound port. Calling it again
     * returns the existing port.
     */
    public int startMetrics(int metricsPort) {
        if (metricsHttp == null) {
            metricsHttp = new MetricsHttpServer(metrics, host, metricsPort);
        }
        return metricsHttp.port();
    }

    /** The metrics port, or -1 when {@link #startMetrics} has not run. */
    public int metricsPort() {
        return metricsHttp == null ? -1 : metricsHttp.port();
    }

    @Override
    public void close() {
        if (metricsHttp != null) {
            metricsHttp.close();
            metricsHttp = null;
        }
        server.shutdown();
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                server.shutdownNow();
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            server.shutdownNow();
        }
        boss.shutdownGracefully(0, 0, TimeUnit.SECONDS);
        worker.shutdownGracefully(0, 0, TimeUnit.SECONDS);
        if (ownsEngine) {
            engine.close();
        }
    }

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args.length > 0 ? args[0] : "data");
        String host = args.length > 1 ? args[1] : DEFAULT_HOST;
        int port = args.length > 2 ? Integer.parseInt(args[2]) : 50051;
        try (NexusServer server = NexusServer.create(directory, host, port)) {
            String metricsEnv = System.getenv("NEXUSDB_METRICS_PORT");
            if (metricsEnv != null && !metricsEnv.isBlank()) {
                int metricsPort = server.startMetrics(Integer.parseInt(metricsEnv));
                System.out.println("NexusDB metrics on " + host + ":" + metricsPort + "/metrics");
            }
            System.out.println("NexusDB listening on " + server.address().getHostString() + ":" + server.port());
            Thread.currentThread().join();
        }
    }
}
