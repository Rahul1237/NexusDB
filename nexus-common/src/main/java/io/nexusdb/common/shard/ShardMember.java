package io.nexusdb.common.shard;

import java.util.Objects;

/** One member of a shard: a host and a port. */
public record ShardMember(String host, int port) {

    public ShardMember {
        Objects.requireNonNull(host, "host");
        if (host.isEmpty()) {
            throw new IllegalArgumentException("host must not be empty");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port must be 1 to 65535");
        }
    }

    /** {@code host:port}, as used by RPC addresses and leader hints. */
    public String address() {
        return host + ":" + port;
    }
}
