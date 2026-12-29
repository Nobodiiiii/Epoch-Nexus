package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.box.TerrainOccupancy;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import net.minecraft.world.entity.Entity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.function.Consumer;

/** The instance running the moving world owns its coordinate transforms and plot storage. */
public final class MovingPlots {
    public interface LevelView { Level nexus$level(); }

    public interface Pose {
        Vec3 local(Vec3 point);
        Vec3 global(Vec3 point);
        default Vec3 normal(Vec3 direction) { return global(direction).subtract(global(Vec3.ZERO)); }
        void rotate(PoseStack stack);
    }

    public interface Provider {
        boolean reserved(Level level, ChunkPos column);
        default boolean excludeReserved(ServerLevel level,TerrainOccupancy occupancy) { return false; }
        UUID id(Level level, ChunkPos column);
        default UUID id(Level level,int cx,int cz) { return id(level,new ChunkPos(cx,cz)); }
        Pose pose(Level level, ChunkPos column);
        boolean ensure(ServerLevel level, ChunkPos column, UUID expected);
        void ticket(ServerLevel level, UUID id, UUID zone, boolean add);
        default ZoneCells requiredRemainder(ServerLevel level, UUID id, java.util.function.Predicate<BlockPos> clearing)
                throws java.io.IOException { return null; }
        default void visibleBounds(ServerLevel level, Consumer<AABB> visit) {}
        default BlockState geometry(Level level,BlockPos pos) { return null; }
        default VoxelShape shape(Level level,BlockPos pos,boolean outline) { return null; }
        default SpaceMotion.Result collide(ServerLevel level, Entity argument, SpaceMotion.Query query) { return null; }
    }

    private static volatile Provider provider;
    private static volatile boolean requiresReservation;
    private MovingPlots() {}
    static void install(Provider value) { provider = value; }
    static void requireReservation() { requiresReservation=true; }
    static boolean excludeReserved(ServerLevel level,TerrainOccupancy occupancy) {
        var current=provider;
        return current==null ? !requiresReservation : current.excludeReserved(level,occupancy);
    }
    public static boolean enabled() { return provider != null; }
    public static ZoneCells requiredRemainder(ServerLevel level, UUID id, java.util.function.Predicate<BlockPos> clearing)
            throws java.io.IOException {
        var current = provider;
        if (current == null) throw new com.nobodiiiii.nexus.box.BoxMigration.Declined("移动空间尚未绑定");
        return current.requiredRemainder(level,id,clearing);
    }
    static BlockState geometry(Level level,BlockPos pos) {
        return provider==null ? null : provider.geometry(level,pos);
    }
    public static VoxelShape shape(BlockGetter access,BlockPos pos,boolean outline) {
        if (provider==null) return null;
        var level=access instanceof Level direct ? direct : access instanceof LevelView view ? view.nexus$level() : null;
        return level==null ? null : provider.shape(level,pos,outline);
    }
    static SpaceMotion.Result collide(ServerLevel level, Entity argument, SpaceMotion.Query query) {
        return provider.collide(level,argument,query);
    }
    static void visibleBounds(ServerLevel level, Consumer<AABB> visit) {
        if (enabled()) provider.visibleBounds(level,visit);
    }
    public static boolean reserved(Level level, ChunkPos column) {
        return enabled() && provider.reserved(level, column);
    }
    public static UUID id(Level level, ChunkPos column) {
        return enabled() ? provider.id(level, column) : null;
    }

    /** A guest can allocate a plot during native assembly, outside every shared column.
     * Reserved space alone grants no rights. Never override an explicit column or cell mask. */
    public static boolean localColumn(Level level, ZoneBounds bounds, int cx, int cz) {
        return enabled() && bounds.isBlockBox() && !bounds.ownsColumn(cx, cz)
            && provider.id(level,cx,cz) != null;
    }
    static Pose pose(Level level, int x, int z) {
        return enabled() ? provider.pose(level, new ChunkPos(x >> 4, z >> 4)) : null;
    }
    static Pose pose(Level level, HitResult hit) {
        if (!(hit instanceof BlockHitResult block) || hit.getType() != HitResult.Type.BLOCK) return null;
        var pos = block.getBlockPos();
        return pose(level, pos.getX(), pos.getZ());
    }
    /** A world ray ends at a world point. Keep the exact grid hit from the
     * same clip for local block callbacks, even after the pose has changed. */
    static final class SpaceHit extends BlockHitResult {
        final UUID space;
        final BlockHitResult local;
        final boolean materialHere;
        SpaceHit(SpaceMotion.Hit hit,boolean materialHere) {
            this(hit.space(),new BlockHitResult(new Vec3(hit.local().x(),hit.local().y(),hit.local().z()),
                Direction.values()[hit.face()],BlockPos.of(hit.cell()),hit.inside()),
                new Vec3(hit.physical().x(),hit.physical().y(),hit.physical().z()),materialHere);
        }
        SpaceHit(UUID space,BlockHitResult local,Vec3 physical,boolean materialHere) {
            super(physical,local.getDirection(),local.getBlockPos(),local.isInside());
            this.space=space;
            this.local=local;
            this.materialHere=materialHere;
        }
        @Override public BlockHitResult withDirection(Direction direction) {
            return new SpaceHit(space,local.withDirection(direction),getLocation(),materialHere);
        }
        @Override public BlockHitResult withPosition(BlockPos pos) {
            return new SpaceHit(space,local.withPosition(pos),getLocation(),materialHere);
        }
    }

    public static UUID hitSpace(BlockHitResult hit) {
        return hit instanceof SpaceHit space ? space.space : null;
    }
    public static BlockHitResult localHit(BlockHitResult hit) {
        return hit instanceof SpaceHit space ? space.local : hit;
    }
    public static HitResult localTarget(HitResult hit,BlockState state) {
        // A proxy forwards the original spatial identity along with its
        // local point. Only the final native clone callback consumes the point.
        return hit instanceof SpaceHit space && !(state.getBlock() instanceof com.nobodiiiii.nexus.box.ZoneProxyBlock)
            ? space.local : hit;
    }

    static Vec3 physical(Level level, HitResult hit) {
        if (hit instanceof SpaceHit) return hit.getLocation();
        var pose = pose(level, hit);
        return pose == null ? hit.getLocation() : pose.global(hit.getLocation());
    }

    /** Probe the peer's own block grid for pickups near the player's physical feet. */
    static Vec3 pickupPosition(Level level, ZoneBounds bounds, Vec3 feet) {
        if (!enabled() || !bounds.isBlockBox()) return feet;
        for (var column : bounds.columns()) {
            var pose = pose(level,column.x*16,column.z*16);
            if (pose == null) continue;
            var at = pose.local(feet);
            if (bounds.nearDrops(true,at.x,at.y,at.z)) return at;
        }
        return feet;
    }

    /** Also check the exterior proxy collar. Never join plots even when their grids touch. */
    static ZoneBounds bind(Level level, ZoneBounds area) {
        if (!enabled() && area.plotId() == null) return area;
        var start = new ChunkPos(area.minChunkX, area.minChunkZ);
        UUID expected = id(level, start);
        if (area.plotId() != null && !area.plotId().equals(expected))
            throw new ZoneBounds.SelectionError("plot_changed", "子世界已卸载或归属已变更，请重新选择");
        for (var c : area.spatial().projectionColumns()) {
            var column = new ChunkPos(c.x, c.z);
            if (expected == null ? reserved(level, column) : !expected.equals(id(level, column)))
                throw new ZoneBounds.SelectionError("plot_boundary", "选区及边界必须位于同一已加载的子世界内");
        }
        return expected == null ? area : area.onPlot(expected);
    }

    public static boolean allowPlacement(ServerLevel level, UUID source, BlockPos support, BlockPos cell) {
        if (!enabled()) return source == null;
        var column = new ChunkPos(cell);
        var expected = id(level, new ChunkPos(support));
        if (!java.util.Objects.equals(source, expected)) return false;
        if (expected == null) return !reserved(level, column) && !reserved(level, new ChunkPos(support));
        if (!expected.equals(id(level, column))) return false;
        for (var face : net.minecraft.core.Direction.Plane.HORIZONTAL)
            if (!expected.equals(id(level, new ChunkPos(cell.relative(face))))) return false;
        return provider.ensure(level, column, expected);
    }
    public static boolean ensure(ServerLevel level, ChunkPos column, UUID expected) {
        return enabled() && provider.ensure(level, column, expected);
    }
    public static void ticket(ServerLevel level, UUID id, UUID zone, boolean add) {
        if (enabled()) provider.ticket(level, id, zone, add);
    }
}
