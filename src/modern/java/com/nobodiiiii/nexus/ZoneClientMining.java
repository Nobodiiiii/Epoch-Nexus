package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.lang.reflect.Field;

/** Updates the native client cursor after authentic input has started the matching vanilla dig. */
final class ZoneClientMining {
    private static final class Fields {
        static final Class<MultiPlayerGameMode> OWNER = MultiPlayerGameMode.class;
        static final Field POS = ZoneNativeMining.field(OWNER, "destroyBlockPos", "f_105191_");
        static final Field PROGRESS = ZoneNativeMining.field(OWNER, "destroyProgress", "f_105193_");
        static final Field TICKS = ZoneNativeMining.field(OWNER, "destroyTicks", "f_105194_");
        static final Field DELAY = ZoneNativeMining.field(OWNER, "destroyDelay", "f_105195_");
        static final Field ACTIVE = ZoneNativeMining.field(OWNER, "isDestroying", "f_105196_");
    }

    static void clear(Minecraft client) {
        var mode = client.gameMode;
        if (mode == null) return;
        var pos = (BlockPos) ZoneNativeMining.read(Fields.POS, mode);
        if (mode.isDestroying() && pos != null && client.level != null && client.player != null)
            client.level.destroyBlockProgress(client.player.getId(), pos, -1);
        ZoneNativeMining.write(Fields.ACTIVE, mode, false);
        ZoneNativeMining.write(Fields.PROGRESS, mode, 0f);
        ZoneNativeMining.write(Fields.TICKS, mode, 0f);
        ZoneNativeMining.write(Fields.DELAY, mode, 0);
    }

    private ZoneClientMining() {}
}
