package io.nexusdb.storage.page;

/**
 * Kind of page stored in the type byte. Codes are part of format version 1.
 */
public enum PageType {
    META(1),
    BITMAP(2),
    INTERNAL(3),
    LEAF(4);

    private final byte code;

    PageType(int code) {
        this.code = (byte) code;
    }

    public byte code() {
        return code;
    }

    public static PageType fromCode(int code) {
        for (PageType type : values()) {
            if (type.code == (byte) code) {
                return type;
            }
        }
        return null;
    }
}
