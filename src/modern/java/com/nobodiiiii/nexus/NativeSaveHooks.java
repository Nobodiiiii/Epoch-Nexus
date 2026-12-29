package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.NexusLog;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;

/** Commands, pause and shutdown advance the same cut on the integrated server thread. */
public final class NativeSaveHooks {
    private NativeSaveHooks() {}

    public static boolean loaned(ServerLevel level) {
        return ZoneCrossInteraction.outstanding(level.getServer());
    }

    public static void drain(ServerLevel level) {
        ZoneWorld.retireClosedCapabilities(level);
        if (loaned(level)) ZoneCrossInteraction.stopping(level);
    }

    public static void save(BlockBoxWorldStore.Session box) throws IOException {
        var level = box.level();
        try {
            if (!level.players().isEmpty()) ZoneObserverSession.checkpointBox(box,level.players().get(0));
        } catch (Exception failure) { throw new IOException("原生玩家检查点写入失败",failure); }
        box.saveRegion();
    }

    static void paused(ServerLevel level) {
        if (level == null || !BlockBoxWorldStore.hasSessions() || !level.getServer().isSameThread()) return;
        var box = BlockBoxWorldStore.session(level);
        if (box == null || box.archived()) return;
        try { box.checkpoint(); }
        catch (Exception failure) { Nexus.bridge().diagnostics.put("zoneBoxSaveError",failure.toString()); }
    }

    static void stopping(ServerLevel level) {
        if (level == null || !BlockBoxWorldStore.hasSessions()) return;
        var box = BlockBoxWorldStore.session(level);
        if (box == null) return;
        try { box.finishSaving(); }
        catch (Exception failure) {
            Nexus.bridge().diagnostics.put("zoneBoxSaveError",failure.toString());
            NexusLog.ERROR.log("zoneBoxSaveError "+failure,failure);
        }
    }
}
