package com.nobodiiiii.nexus;

/** A native argument. Never insert one into a world's live entity collections. */
public interface ActorReference {
    ActorLink nexusLink();
    /** Only called by the reference's owning thread from an authenticated sample. */
    void nexusRefresh();
    /** Alias the level's existing native menu on a player reference for the duration of its loan. */
    default void nexusMenu(Object menu) {}
    /** Synchronize native removal state so final isRemoved()/isDead caches retire immediately. */
    default void nexusRemoved() {}
    default boolean nexusAdopt(Object frozen) { return false; }
    default boolean nexusHasState() { return false; }
    default boolean nexusRestore(String key) { return false; }
    default void nexusStore(String key,boolean present,boolean closing) {}
}
