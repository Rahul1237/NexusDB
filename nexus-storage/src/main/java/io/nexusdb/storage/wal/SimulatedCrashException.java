package io.nexusdb.storage.wal;

import io.nexusdb.common.NexusDbException;

/**
 * A simulated process crash. The unforced log buffer is discarded and callers must not treat the operation as durable.
 */
public final class SimulatedCrashException extends NexusDbException {

    public SimulatedCrashException() {
        super("simulated crash before the log force");
    }
}
