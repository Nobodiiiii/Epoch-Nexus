package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.List;

public final class BlockBoxGuards {
    private BlockBoxGuards() {}

    public static boolean owns(ZoneBounds bounds, boolean special, BlockPos pos) {
        if (!bounds.isBlockBox()) throw new IllegalArgumentException("原生方块盒守卫需要 BLOCK_BOX");
        return special == bounds.ownsBlock(pos.getX(), pos.getY(), pos.getZ());
    }

    public static boolean owns(Level level, ZoneBounds bounds, boolean special, BlockPos pos) {
        return owns(bounds, special, pos) || special
            && MovingPlots.localColumn(level, bounds, pos.getX() >> 4, pos.getZ() >> 4);
    }

    public static boolean permitsWrite(ServerLevel level, BlockPos pos) {
        var session = BlockBoxWorldStore.session(level);
        return session == null || session.permitsWrite(pos);
    }

    public static void filterExplosion(ServerLevel level, BlockPos origin, List<BlockPos> affected) {
        var session = BlockBoxWorldStore.session(level);
        if (session != null) {
            if (!session.permitsWrite(origin)) affected.clear();
            else affected.removeIf(pos -> !session.permitsWrite(pos));
        }
    }
}
