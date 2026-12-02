package io.nexusdb.common.shard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Membership of every shard, loaded from a text config file.
 *
 * <p>Format, one shard per line:
 *
 * <pre>
 * # comment
 * shard 0: 127.0.0.1:5011 127.0.0.1:5012 127.0.0.1:5013
 * shard 1: 127.0.0.1:6011 127.0.0.1:6012 127.0.0.1:6013
 * </pre>
 *
 * Blank lines and lines starting with {@code #} are ignored. Shard ids are
 * unique and non-negative; every shard has at least one member. Files are
 * validated at parse time; a bad line throws {@link IllegalArgumentException}.
 */
public final class ShardConfig {

    /** One shard and its members, in config order. */
    public record Shard(int id, List<ShardMember> members) {
        public Shard {
            if (id < 0) {
                throw new IllegalArgumentException("shard id must be >= 0");
            }
            Objects.requireNonNull(members, "members");
            if (members.isEmpty()) {
                throw new IllegalArgumentException("shard must have at least one member");
            }
            members = List.copyOf(members);
        }
    }

    private final List<Shard> shards;

    public ShardConfig(List<Shard> shards) {
        Objects.requireNonNull(shards, "shards");
        if (shards.isEmpty()) {
            throw new IllegalArgumentException("config must describe at least one shard");
        }
        for (int i = 0; i < shards.size(); i++) {
            for (int j = i + 1; j < shards.size(); j++) {
                if (shards.get(i).id() == shards.get(j).id()) {
                    throw new IllegalArgumentException("duplicate shard id " + shards.get(i).id());
                }
            }
        }
        this.shards = List.copyOf(shards);
    }

    public static ShardConfig parse(String text) {
        Objects.requireNonNull(text, "text");
        List<Shard> shards = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        for (int lineNumber = 0; lineNumber < lines.length; lineNumber++) {
            String line = lines[lineNumber].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String where = "line " + (lineNumber + 1) + ": ";
            String[] parts = line.split(":", 2);
            if (parts.length != 2) {
                throw new IllegalArgumentException(where + "expected 'shard <id>: <host:port> ...'");
            }
            String[] head = parts[0].trim().split("\\s+");
            if (head.length != 2 || !head[0].equals("shard")) {
                throw new IllegalArgumentException(where + "expected 'shard <id>: <host:port> ...'");
            }
            int id;
            try {
                id = Integer.parseInt(head[1]);
            } catch (NumberFormatException failure) {
                throw new IllegalArgumentException(where + "shard id is not a number: " + head[1]);
            }
            List<ShardMember> members = new ArrayList<>();
            for (String token : parts[1].trim().split("\\s+")) {
                if (token.isEmpty()) {
                    continue;
                }
                String[] hostPort = token.split(":", 2);
                if (hostPort.length != 2) {
                    throw new IllegalArgumentException(where + "member is not host:port: " + token);
                }
                int port;
                try {
                    port = Integer.parseInt(hostPort[1]);
                } catch (NumberFormatException failure) {
                    throw new IllegalArgumentException(where + "port is not a number: " + token);
                }
                members.add(new ShardMember(hostPort[0], port));
            }
            try {
                shards.add(new Shard(id, members));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException(where + failure.getMessage());
            }
        }
        try {
            return new ShardConfig(shards);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException(failure.getMessage());
        }
    }

    public static ShardConfig read(Path file) {
        Objects.requireNonNull(file, "file");
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalArgumentException("cannot read shard config " + file + ": " + failure.getMessage(), failure);
        }
    }

    public List<Shard> shards() {
        return shards;
    }

    public int shardCount() {
        return shards.size();
    }
}
