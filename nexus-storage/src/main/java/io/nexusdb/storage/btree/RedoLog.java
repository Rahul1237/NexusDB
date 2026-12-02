package io.nexusdb.storage.btree;

import io.nexusdb.storage.page.Page;
import java.util.List;
import java.util.Map;

/**
 * Receives one tree mutation after the in-memory pages are ready and before they are published.
 * The implementation appends redo, and for {@code sync=always} forces the log, before it returns.
 * It stamps {@link Page#setPageLsn(long)} on each published page.
 */
public interface RedoLog {

    void commit(
            Map<Integer, Page> after,
            List<Integer> allocated,
            List<Integer> freed,
            int previousRoot,
            int newRoot);
}
