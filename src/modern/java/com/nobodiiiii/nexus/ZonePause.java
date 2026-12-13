package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.client.server.IntegratedServer;

/** Keep vanilla's pause, autosave and keepalive path on both integrated servers. */
public final class ZonePause {
    private ZonePause() {}

    public static boolean serverPaused(boolean local, IntegratedServer server) {
        if (local || server.isPublished()) return local;
        var sync = ZoneLocalSession.frames();
        return sync != null && sync.pausedByPeer();
    }

    // Paused ticks skip Forge's ServerTickEvent. Only service control messages, never tick the world here.
    public static void tickPaused(IntegratedServer server) {
        if (!server.isPublished() && !WorldAccess.closing() && Nexus.instance != null && Nexus.bridge().needsWorldTick())
            Nexus.instance.pollCommands(server);
    }
}
