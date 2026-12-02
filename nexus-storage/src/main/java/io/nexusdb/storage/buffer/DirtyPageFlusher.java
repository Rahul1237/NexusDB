package io.nexusdb.storage.buffer;

import io.nexusdb.storage.page.Page;

/**
 * Called before a dirty frame is written to the page file.
 * The implementation forces the log through {@code page.pageLsn()} and must
 * not call the buffer pool. A throw leaves the frame resident and dirty.
 */
@FunctionalInterface
public interface DirtyPageFlusher {

    void beforeWrite(Page page);
}
