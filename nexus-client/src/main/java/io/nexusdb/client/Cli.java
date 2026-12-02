package io.nexusdb.client;

import io.grpc.StatusRuntimeException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Command-line client. Arguments are UTF-8 text unless a value is prefixed with {@code 0x} and is hex.
 *
 * <pre>
 * java -cp ... io.nexusdb.client.Cli host:port put key value
 * java -cp ... io.nexusdb.client.Cli host:port get key
 * java -cp ... io.nexusdb.client.Cli host:port delete key
 * java -cp ... io.nexusdb.client.Cli host:port cas key expected|absent update|delete
 * java -cp ... io.nexusdb.client.Cli host:port scan [start] [end] [limit]
 * </pre>
 */
public final class Cli {

    private Cli() {
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            usage();
            System.exit(2);
        }
        String[] hostPort = args[0].split(":", 2);
        if (hostPort.length != 2) {
            usage();
            System.exit(2);
        }
        String host = hostPort[0];
        int port = Integer.parseInt(hostPort[1]);
        String command = args[1];
        try (NexusClient client = NexusClient.connect(host, port)) {
            switch (command) {
                case "put" -> {
                    require(args, 4);
                    client.put(bytes(args[2]), bytes(args[3]));
                    System.out.println("ok");
                }
                case "get" -> {
                    require(args, 3);
                    Optional<byte[]> value = client.get(bytes(args[2]));
                    if (value.isEmpty()) {
                        System.out.println("missing");
                    } else {
                        System.out.println(render(value.get()));
                    }
                }
                case "delete" -> {
                    require(args, 3);
                    System.out.println(client.delete(bytes(args[2])) ? "removed" : "missing");
                }
                case "cas" -> {
                    require(args, 5);
                    byte[] expected = "absent".equals(args[3]) ? null : bytes(args[3]);
                    byte[] update = "delete".equals(args[4]) ? null : bytes(args[4]);
                    System.out.println(client.compareAndSet(bytes(args[2]), expected, update) ? "applied" : "rejected");
                }
                case "scan" -> {
                    byte[] start = args.length > 2 ? bytes(args[2]) : null;
                    byte[] end = args.length > 3 ? bytes(args[3]) : null;
                    int limit = args.length > 4 ? Integer.parseInt(args[4]) : 100;
                    List<NexusClient.Entry> entries = client.scan(start, end, limit);
                    for (NexusClient.Entry entry : entries) {
                        System.out.println(render(entry.key()) + " " + render(entry.value()));
                    }
                }
                default -> {
                    usage();
                    System.exit(2);
                }
            }
        } catch (StatusRuntimeException failure) {
            System.err.println(NexusClient.describe(failure));
            System.exit(1);
        }
    }

    private static void require(String[] args, int count) {
        if (args.length < count) {
            usage();
            System.exit(2);
        }
    }

    private static byte[] bytes(String text) {
        if (text.startsWith("0x") || text.startsWith("0X")) {
            return HexFormat.of().parseHex(text.substring(2));
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String render(byte[] value) {
        for (byte piece : value) {
            if (piece < 0x20 || piece > 0x7E) {
                return "0x" + HexFormat.of().formatHex(value);
            }
        }
        return new String(value, StandardCharsets.UTF_8);
    }

    private static void usage() {
        System.err.println("usage: Cli host:port put|get|delete|cas|scan ...");
    }
}
