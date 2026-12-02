package io.nexusdb.common;

/**
 * The on-disk bytes failed an integrity check. The store does not repair them.
 */
public final class CorruptionException extends NexusDbException {

    public CorruptionException(String message) {
        super(message);
    }
}
