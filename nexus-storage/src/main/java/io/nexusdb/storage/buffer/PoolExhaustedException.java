package io.nexusdb.storage.buffer;

import io.nexusdb.common.NexusDbException;

/**
 * Every frame is pinned, so the pool cannot load another page.
 */
public final class PoolExhaustedException extends NexusDbException {

    public PoolExhaustedException(String message) {
        super(message);
    }
}
