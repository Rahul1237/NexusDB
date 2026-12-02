package io.nexusdb.storage.btree;

import io.nexusdb.storage.page.PageLayout;

/**
 * Cell layout inside a tree page. The 32-byte page header stays as format version 1 defined it.
 * Slots grow upward from the start of the body. Payloads grow downward from the checksum.
 */
final class NodeLayout {

    static final int MAX_KEY_LENGTH = 256;
    static final int MAX_VALUE_LENGTH = 1024;
    static final int MIN_USED = PageLayout.bodySize() / 2;
    static final int SLOT_BYTES = 2;
    static final int LEAF_PREFIX = 4;
    static final int INTERNAL_PREFIX = 6;

    private NodeLayout() {
    }

    static int leafCellBytes(int keyLength, int valueLength) {
        return SLOT_BYTES + LEAF_PREFIX + keyLength + valueLength;
    }

    static int internalCellBytes(int keyLength) {
        return SLOT_BYTES + INTERNAL_PREFIX + keyLength;
    }
}
