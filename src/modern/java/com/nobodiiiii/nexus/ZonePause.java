package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.client.server.IntegratedServer;

/** Keep vanilla's pause, autosave and keepalive path on both integrated servers. */
public final class ZonePause {
    private ZonePause() {}

    public static boolean serverPaused(boolean local, IntegratedServer server) {
        return server.isPublished() ? local : ZoneLocalSession.serverPaused(local);
    }

    /** Keep tickets, light and chunk I/O moving while the outer server loop
     * handles login, network traffic and the normal end-of-tick mount pump. */
    public static boolean tickLevel(net.minecraft.server.level.ServerLevel level,
                                    java.util.function.BooleanSupplier time) {
        if (!ZoneEntry.waiting(level.getServer())) return true;
        level.getChunkSource().tick(time,false);
        return false;
    }

    // Paused ticks skip Forge's ServerTickEvent. Only service control messages, never tick the world here.
    public static void tickPaused(IntegratedServer server) {
        if (server != null && !server.isPublished() && com.nobodiiiii.nexus.box.BlockBoxWorldStore.hasSessions())
            NativeSaveHooks.paused(server.overworld());
        if (!server.isPublished() && !WorldAccess.closing() && Nexus.instance != null && Nexus.bridge().needsWorldTick())
            Nexus.instance.pollCommands(server);
    }
}
