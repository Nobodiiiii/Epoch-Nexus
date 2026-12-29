package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** One inventory click on the owning server. No input, snapshot or lease is reserved during a save. */
final class ZonePlayerSwitch {
    // ServerGamePacketListenerImpl checks new collisions with this inset. Use the smaller
    // movement tolerance of the two generations, including when returning to the legacy player.
    static final double CONTACT_EPSILON = 1.0E-5F;

    static final class Blocked extends IOException {
        Blocked(String message) { super(message); }
    }

    enum Result {
        WAIT(null), STARTED(null), CHANGED("player_changed"), TIMEOUT("player_timeout"),
        SAVING("player_saving"), OFFLINE("offline"), BUSY("player_busy"), RIDING("player_riding"), ITEMS("busy");

        final String message;
        Result(String message) { this.message = message; }
    }

    private final ZoneSessionState.State expected;
    private final boolean openInventory;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    private boolean sawSave;

    ZonePlayerSwitch(ZoneSessionState.State expected, boolean openInventory) {
        this.expected = expected;
        this.openInventory = openInventory;
        sawSave = ZoneLocalSession.saving();
    }

    boolean openInventory() { return openInventory; }

    static boolean available() {
        return Features.HANDOFF_MANUAL && (Features.INVENTORY_CONNECT || ZoneLocalSession.activeBoxOwner() != null);
    }

    Result poll(Function<ZoneSessionState.State,Result> start) {
        if (!Features.HANDOFF_MANUAL) return Result.OFFLINE;
        if (expected != ZoneLocalSession.activeBoxOwner() || WorldAccess.closing()) return Result.CHANGED;
        boolean saving = ZoneLocalSession.saving();
        sawSave |= saving;
        if (System.nanoTime() >= deadline) return saving ? Result.SAVING : Result.TIMEOUT;
        // The tick publishes the boundary flag just after the save barrier opens.
        if (saving || sawSave && WorldAccess.zoneBoundaryBlocked()) return Result.WAIT;
        if (!ZoneLocalSession.interactions() || !ZoneLocalSession.canStartCrossing()) return Result.OFFLINE;
        return start.apply(expected);
    }

    static String rollback(String reason) {
        if ("collision".equals(reason)) return "player_collision";
        if ("terrain".equals(reason)) return "player_terrain";
        return "player_failed";
    }
}
