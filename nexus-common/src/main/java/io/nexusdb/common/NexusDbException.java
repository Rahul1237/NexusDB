package io.nexusdb.common;

/**
 * Failure of a NexusDB operation that is not a detected storage corruption.
 */
public class NexusDbException extends RuntimeException {

    public NexusDbException(String message) {
        super(message);
    }

    public NexusDbException(String message, Throwable cause) {
        super(message, cause);
    }
}
