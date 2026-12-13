package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import java.util.List;

public final class BlockBoxGuards {
    private BlockBoxGuards() {}

    public static boolean owns(ZoneBounds bounds, boolean special, BlockPos pos) {
        if (!bounds.isBlockBox()) throw new IllegalArgumentException("原生方块盒守卫需要 BLOCK_BOX");
        return special == bounds.ownsBlock(pos.getX(), pos.getY(), pos.getZ());
    }

    public static boolean permitsWrite(ServerLevel level, BlockPos pos) {
        var session = BlockBoxWorldStore.session(level);
        return session == null || session.permitsWrite(pos);
    }

    public static boolean permitsFlow(ServerLevel level, BlockPos from, BlockPos to) {
        return permitsWrite(level, from) && permitsWrite(level, to);
    }

    public static void filterExplosion(ServerLevel level, BlockPos origin, List<BlockPos> affected) {
        var session = BlockBoxWorldStore.session(level);
        if (session != null) {
            if (!session.permitsWrite(origin)) affected.clear();
            else affected.removeIf(pos -> !session.permitsWrite(pos));
        }
    }

    public static boolean permitsPiston(ServerLevel level, Direction movement, List<BlockPos> push, List<BlockPos> destroy) {
        var session = BlockBoxWorldStore.session(level);
        if (session == null) return true;
        for (var pos : destroy) if (!session.permitsWrite(pos)) return false;
        for (var pos : push) if (!session.permitsWrite(pos) || !session.permitsWrite(pos.relative(movement))) return false;
        return true;
    }
}
