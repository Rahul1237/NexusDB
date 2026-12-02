package io.nexusdb.storage.wal;

import io.nexusdb.storage.btree.RedoLog;
import io.nexusdb.storage.page.Page;
import io.nexusdb.storage.page.PageType;
import java.util.List;
import java.util.Map;

/**
 * Turns one tree mutation into redo records. {@code sync=always} forces the log before it returns.
 */
public final class EngineJournal implements RedoLog {

    private final Wal wal;
    private final boolean forceOnCommit;

    public EngineJournal(Wal wal, boolean forceOnCommit) {
        this.wal = wal;
        this.forceOnCommit = forceOnCommit;
    }

    @Override
    public void commit(
            Map<Integer, Page> after,
            List<Integer> allocated,
            List<Integer> freed,
            int previousRoot,
            int newRoot) {
        for (Page page : after.values()) {
            if (allocated.contains(page.pageId())) {
                wal.append(WalRecord.ALLOC, page.pageId(), new byte[] {page.type().code()});
            }
        }
        for (Page page : after.values()) {
            byte[] payload;
            int type;
            if (page.type() == PageType.LEAF) {
                payload = WalRecord.leafPayload(page);
                type = WalRecord.LEAF;
            } else if (page.type() == PageType.INTERNAL) {
                payload = WalRecord.internalPayload(page);
                type = WalRecord.INTERNAL;
            } else {
                throw new IllegalArgumentException("page " + page.pageId() + " is not a tree page");
            }
            long lsn = wal.append(type, page.pageId(), payload);
            page.setPageLsn(lsn);
        }
        if (newRoot != previousRoot) {
            wal.append(WalRecord.NEW_ROOT, newRoot, new byte[0]);
        }
        for (int pageId : freed) {
            wal.append(WalRecord.FREE, pageId, new byte[0]);
        }
        wal.append(WalRecord.COMMIT, 0, new byte[0]);
        if (forceOnCommit) {
            wal.force();
        }
    }
}
