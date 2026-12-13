package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.util.BlockSnapshot;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Native preflight for structures whose complete write set must stay with one authority. */
final class ZoneStructureFence {
    static boolean rejectPiston(LevelAccessor world, BlockPos base, Direction facing, boolean extending,
                                Supplier<PistonStructureResolver> resolver) {
        if (!(world instanceof ServerLevel level) || !ZoneTicketManager.hasZone(level) && BlockBoxWorldStore.session(level) == null) return false;
        Predicate<BlockPos> writable = pos -> canWrite(level, pos);
        if (!writable.test(base) || !writable.test(base.relative(facing))) return true;
        var motion = resolver.get();
        if (motion == null || !motion.resolve()) return false;
        var movement = extending ? facing : facing.getOpposite();
        boolean blocked = BlockBoxWorldStore.session(level) == null
            ? touchesMirror(writable, movement, motion.getToPush(), motion.getToDestroy())
            : !BlockBoxGuards.permitsPiston(level, movement, motion.getToPush(), motion.getToDestroy());
        if (blocked) Nexus.bridge().diagnostics.put("zoneBlockedPiston", base.toShortString());
        return blocked;
    }

    static boolean touchesMirror(Predicate<BlockPos> writable, Direction movement, List<BlockPos> push, List<BlockPos> destroy) {
        return destroy.stream().anyMatch(writable.negate())
            || push.stream().anyMatch(pos -> !writable.test(pos) || !writable.test(pos.relative(movement)));
    }

    static boolean rejectPlacement(LevelAccessor world, List<BlockSnapshot> changes) {
        if (!(world instanceof ServerLevel level) || !ZoneTicketManager.hasZone(level) && BlockBoxWorldStore.session(level) == null) return false;
        Predicate<BlockPos> writable = pos -> canWrite(level, pos);
        for (BlockSnapshot change : changes) {
            if (!rejectShape(writable, change.getPos(), change.getCurrentBlock())) continue;
            Nexus.bridge().diagnostics.put("zoneBlockedStructure", change.getPos().toShortString());
            return true;
        }
        return false;
    }

    static boolean rejectShape(Predicate<BlockPos> writable, BlockPos pos, BlockState state) {
        if (!writable.test(pos)) return true;
        for (Direction side : Direction.Plane.HORIZONTAL)
            if (ZoneColumnTransition.connects(state, side) && !writable.test(pos.relative(side))) return true;
        return false;
    }

    private static boolean canWrite(ServerLevel level, BlockPos position) {
        return ZoneTicketManager.canEditTile(level, position);
    }

    private ZoneStructureFence() {}
}
