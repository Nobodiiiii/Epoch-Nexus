package com.nobodiiiii.nexus;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.terrain.TerrainCell.Box;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;
import java.util.function.Function;

import static com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_COLLIDER_BAKED;

/** Sable normally bakes at ZERO and memoizes by BlockState. A projected state
 * alone cannot identify a collider. Keep the position until its native shape
 * has been resolved, then share a bake only for identical geometry. */
public final class SableVoxels {
    public interface Bakery { SableVoxels nexus$voxels(); }

    private record Key(BlockState state,List<Box> boxes) {}
    private final Function<BlockState,Object> local;
    private final Function<Key,Object> projected;
    // Same scope as Sable's mutable PhysicsColliderBlockGetter, per bakery.
    private List<Box> current;

    public SableVoxels(Function<BlockState,Object> build,Function<BlockState,Object> local) {
        this.local=local;
        projected=net.minecraft.Util.memoize(key -> build.apply(key.state));
    }

    public Object bake(BlockState state) {
        return current==null ? local.apply(state) : projected.apply(new Key(state,current));
    }

    public VoxelShape collision(VoxelShape original) {
        if (current==null) return original;
        SPACE_COLLIDER_BAKED.hit();
        return ModernTerrain.shape(current);
    }

    private static List<Box> terrain(Level level,BlockPos pos) {
        var world=ZoneWorld.of(level);
        if (world==null || !world.readingCollisions()) return null;
        var cell=world.query(pos.getX(),pos.getY(),pos.getZ());
        return cell==null ? null : cell.collision();
    }

    public static VoxelShape shape(BlockGetter access,BlockPos pos,BlockState state) {
        if (state.isAir()) return null;
        var level=access instanceof Level world ? world : access instanceof MovingPlots.LevelView source ? source.nexus$level() : null;
        if (level==null) return null;
        var view=SableStorage.view(level,pos);
        if (view!=null && (state==view.shape() || state==view.material())) return view.collision();
        var boxes=terrain(level,pos);
        return boxes==null ? null : ModernTerrain.shape(boxes);
    }

    public static BlockState material(BlockGetter access,BlockPos pos,BlockState state) {
        if (!(state.getBlock() instanceof ZoneProxyBlock) || !(access instanceof MovingPlots.LevelView source)) return state;
        var view=SableStorage.view(source.nexus$level(),pos);
        return view==null ? state : view.material();
    }

    public static Object at(ServerLevel level,BlockPos pos,Object bakery,BlockState state,Operation<Object> call) {
        // Rapier re-bakes the neighbours through Level, but classifies them through
        // LevelAccelerator. Both reads must use the same owner sample, even when
        // the Level read returned raw air or a locally resolvable block state.
        var view=SableStorage.view(level,pos);
        var boxes=view!=null ? view.sample().collision() : terrain(level,pos);
        if (view==null && boxes==null) return call.call(bakery,state);
        var voxels=((Bakery)bakery).nexus$voxels();
        var previous=voxels.current;
        voxels.current=boxes;
        try { return call.call(bakery,view!=null ? view.material() : state); }
        finally { voxels.current=previous; }
    }
}
