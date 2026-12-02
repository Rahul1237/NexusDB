package io.nexusdb.server;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.channel.nio.NioEventLoopGroup;
import io.grpc.netty.shaded.io.netty.channel.socket.nio.NioServerSocketChannel;
import io.nexusdb.common.NexusDbException;
import io.nexusdb.common.metrics.MetricsRegistry;
import io.nexusdb.raft.FilePersistentState;
import io.nexusdb.raft.FileRaftLog;
import io.nexusdb.raft.PersistentState;
import io.nexusdb.raft.RaftNode;
import io.nexusdb.storage.engine.LocalEngine;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One replicated node: a gRPC server that serves {@code NexusKv} and the {@code Raft} service on
 * one port, a {@link KvStateMachine} over a persisted {@link LocalEngine}, and a ticking Raft node.
 *
 * <p>The Raft log, term/vote, snapshot, and the state machine's dedup cursor
 * are durable on disk ({@code raft.log}, {@code raft.state},
 * {@code raft.snapshot}, {@code kv-dedup.log}); {@link #create} reopens an
 * existing data directory and recovers them.
 */
public final class ReplicatedServer implements AutoCloseable {

    public static final String DEFAULT_HOST = "127.0.0.1";

    /** One cluster member. The list given to {@link #configurePeers} must include this node. */
    public record Peer(int id, String host, int port) {

        public String address() {
            return host + ":" + port;
        }
    }

    private final int selfId;
    private final LocalEngine engine;
    private final KvStateMachine machine;
    private final Server server;
    private final NioEventLoopGroup boss;
    private final NioEventLoopGroup worker;
    private final String host;
    private final AtomicReference<RaftNode> node;
    private final AtomicReference<List<Peer>> peersRef;
    private final MetricsRegistry metrics;
    private final FileRaftLog raftLog;
    private final FilePersistentState persistentState;
    private MetricsHttpServer metricsHttp;
    private GrpcRaftTransport transport;
    private ScheduledExecutorService ticker;
    private boolean closed;

    private ReplicatedServer(
            int selfId, LocalEngine engine, KvStateMachine machine, Server server,
            NioEventLoopGroup boss, NioEventLoopGroup worker, String host,
            AtomicReference<RaftNode> node, AtomicReference<List<Peer>> peersRef, MetricsRegistry metrics,
            FileRaftLog raftLog, FilePersistentState persistentState) {
        this.selfId = selfId;
        this.engine = engine;
        this.machine = machine;
        this.server = server;
        this.boss = boss;
        this.worker = worker;
        this.host = host;
        this.node = node;
        this.peersRef = peersRef;
        this.metrics = metrics;
        this.raftLog = raftLog;
        this.persistentState = persistentState;
    }

    public static ReplicatedServer create(Path directory, int selfId, String host, int port) {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(host, "host");
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be 0 to 65535");
        }
        try {
            Files.createDirectories(directory);
        } catch (IOException failure) {
            throw new NexusDbException("Failed to create data directory " + directory, failure);
        }
        // Reopen recovery: an existing engine replays its WAL; durable raft
        // files and the dedup journal are picked up below.
        LocalEngine engine = Files.exists(directory.resolve("pages.db"))
                ? LocalEngine.open(directory)
                : LocalEngine.create(directory);
        KvStateMachine machine =
                new KvStateMachine(engine, KvStateMachine.DEFAULT_WINDOW, directory.resolve(DedupJournal.FILE));
        FilePersistentState persistentState;
        FileRaftLog raftLog;
        try {
            persistentState = new FilePersistentState(directory);
            raftLog = new FileRaftLog(directory);
        } catch (RuntimeException failure) {
            engine.close();
            throw failure;
        }
        AtomicReference<RaftNode> nodeRef = new AtomicReference<>();
        AtomicReference<List<Peer>> peersRef = new AtomicReference<>(List.of());
        MetricsRegistry metrics = new MetricsRegistry();
        NioEventLoopGroup boss = new NioEventLoopGroup(1);
        NioEventLoopGroup worker = new NioEventLoopGroup();
        ReplicatedServer holder;
        try {
            Server server = NettyServerBuilder.forAddress(new InetSocketAddress(host, port))
                    .channelType(NioServerSocketChannel.class)
                    .bossEventLoopGroup(boss)
                    .workerEventLoopGroup(worker)
                    .maxInboundMessageSize(NexusServer.DEFAULT_MAX_INBOUND_MESSAGE_BYTES)
                    .addService(new RaftGrpcService(nodeRef))
                    .addService(new ReplicatedKvService(
                            nodeRef, machine, engine, () -> {
                                RaftNode current = nodeRef.get();
                                Integer leader = current == null ? null : current.leaderId();
                                if (leader == null) {
                                    return "";
                                }
                                for (Peer peer : peersRef.get()) {
                                    if (peer.id() == leader) {
                                        return peer.address();
                                    }
                                }
                                return "";
                            }, metrics))
                    .build()
                    .start();
            holder = new ReplicatedServer(
                    selfId, engine, machine, server, boss, worker, host, nodeRef, peersRef, metrics,
                    raftLog, persistentState);
            return holder;
        } catch (IOException failure) {
            boss.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            worker.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            raftLog.close();
            persistentState.close();
            closeQuietly(machine);
            engine.close();
            throw new NexusDbException("Failed to start the replicated server on " + host + ":" + port, failure);
        }
    }

    private String peerAddress(int id) {
        for (Peer peer : peersRef.get()) {
            if (peer.id() == id) {
                return peer.address();
            }
        }
        return "";
    }

    /**
     * Creates the Raft node and starts the election/heartbeat ticker. Call after every member is
     * listening, so the peer addresses are known. Must be called once.
     */
    public synchronized void configurePeers(List<Peer> members) {
        Objects.requireNonNull(members, "members");
        if (node.get() != null) {
            throw new IllegalStateException("peers are already configured");
        }
        boolean hasSelf = false;
        int[] ids = new int[members.size()];
        for (int i = 0; i < members.size(); i++) {
            ids[i] = members.get(i).id();
            if (ids[i] == selfId) {
                hasSelf = true;
            }
        }
        if (!hasSelf) {
            throw new IllegalArgumentException("peer list must include this node " + selfId);
        }
        peersRef.set(List.copyOf(members));
        transport = new GrpcRaftTransport(peersRef.get(), selfId, node);
        RaftNode raftNode = new RaftNode(
                selfId, ids, raftLog, machine, transport, null, metrics, persistentState);
        node.set(raftNode);
        ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "nexus-raft-" + selfId);
            thread.setDaemon(true);
            return thread;
        });
        ticker.scheduleAtFixedRate(
                () -> raftNode.tick(System.currentTimeMillis()), 0, 15, TimeUnit.MILLISECONDS);
    }

    public boolean isLeader() {
        RaftNode current = node.get();
        return current != null && current.role() == RaftNode.Role.LEADER;
    }

    public String leaderAddress() {
        RaftNode current = node.get();
        if (current == null || current.leaderId() == null) {
            return null;
        }
        String address = peerAddress(current.leaderId());
        return address.isEmpty() ? null : address;
    }

    public long commitIndex() {
        RaftNode current = node.get();
        return current == null ? 0 : current.commitIndex();
    }

    /**
     * Takes a snapshot of the state machine and compacts the local log through {@code index}.
     * Test/operations hook — normal replication never requires calling this.
     */
    public void compact(long index) {
        RaftNode current = node.get();
        if (current == null) {
            throw new IllegalStateException("peers are not configured");
        }
        current.compact(index);
    }

    /** The Raft member id of this server. */
    public int id() {
        return selfId;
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

    /** The metrics registry this server increments (KV ops and Raft events). */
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
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        if (metricsHttp != null) {
            metricsHttp.close();
            metricsHttp = null;
        }
        if (ticker != null) {
            ticker.shutdownNow();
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
        if (transport != null) {
            transport.close();
        }
        raftLog.close();
        persistentState.close();
        closeQuietly(machine);
        engine.close();
    }

    /**
     * Closes the state machine's dedup journal best-effort. Entries are force-synced on
     * every append, so a close-time failure loses nothing; shutdown must never fail here.
     */
    private static void closeQuietly(KvStateMachine machine) {
        try {
            machine.close();
        } catch (IOException ignored) {
            // Journal is durable per entry; nothing to lose.
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("usage: ReplicatedServer <dataDir> <selfId> <host> <port> <id=host:port,...>");
            System.exit(2);
        }
        Path directory = Path.of(args[0]);
        int selfId = Integer.parseInt(args[1]);
        String host = args[2];
        int port = Integer.parseInt(args[3]);
        List<Peer> peers = new ArrayList<>();
        for (String item : args[4].split(",")) {
            String[] idAndAddress = item.split("=", 2);
            String[] hostPort = idAndAddress[1].split(":", 2);
            peers.add(new Peer(Integer.parseInt(idAndAddress[0]), hostPort[0], Integer.parseInt(hostPort[1])));
        }
        try (ReplicatedServer server = ReplicatedServer.create(directory, selfId, host, port)) {
            server.configurePeers(peers);
            String metricsEnv = System.getenv("NEXUSDB_METRICS_PORT");
            if (metricsEnv != null && !metricsEnv.isBlank()) {
                int metricsPort = server.startMetrics(Integer.parseInt(metricsEnv));
                System.out.println("NexusDB metrics on " + host + ":" + metricsPort + "/metrics");
            }
            System.out.println("NexusDB replicated node " + selfId + " on " + server.address());
            Thread.currentThread().join();
        }
    }
}
