package com.nobodiiiii.nexus;

/** The public Forge namespace is independent of the on-disk Nexus save layout. */
public final class ModIdentity {
    public static final String ID = "epoch_nexus";
    public static final String STORED_ITEM = ID + ":unavailable_item";
    public static final String UNKNOWN_BLOCK = ID + ":unknown_block";

    private ModIdentity() {}
}
