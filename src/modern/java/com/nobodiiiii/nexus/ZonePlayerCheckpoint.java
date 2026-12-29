package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** A loan stays attached to the world that supplied the inventory, even after
 * a native dimension change. Live actions have their own receipt slot. */
final class ZonePlayerCheckpoint {
    private ZonePlayerCheckpoint() {}

    static void offered(ServerLevel level, ServerPlayer player, ZoneInventoryLoan loan) throws Exception {
        checkpoint(level, player, loan, false);
    }

    static void returned(ServerLevel level, ZoneLoanSource<ServerPlayer> source) throws Exception {
        checkpoint(level, source.player, source.loan, true);
    }

    private static void checkpoint(ServerLevel level, ServerPlayer player, ZoneInventoryLoan loan, boolean returning) throws Exception {
        if (loan.liveAction()) return;
        var box = BlockBoxWorldStore.session(level);
        if (box != null) {
            ZoneObserverSession.checkpointBox(box, player, loan, returning);
            return;
        }
        var columns = StreamingWorld.columnAccess(level);
        ZoneObserverSession.checkpointInteraction(player, columns.service(), columns.lease(), loan, returning);
    }
}
