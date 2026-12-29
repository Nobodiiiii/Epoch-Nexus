package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** The native segment has already been traced. Only the standard shape contracts
 * can be evaluated independently on the spatial host. */
public final class SpaceClip {
    private SpaceClip() {}

    private static final class Native {
        static final Field BLOCK=ModernPlatform.mappedField(ClipContext.class,"f_45684_");
        static final Field FLUID=ModernPlatform.mappedField(ClipContext.class,"f_45685_");
        static final Field COLLISION=ModernPlatform.mappedField(ClipContext.class,"f_45686_");
        static final Method BLOCK_SHAPE=ObfuscationReflectionHelper.findMethod(ClipContext.class,"m_45694_",
            BlockState.class,BlockGetter.class,BlockPos.class);
        static final Method FLUID_SHAPE=ObfuscationReflectionHelper.findMethod(ClipContext.class,"m_45698_",
            FluidState.class,BlockGetter.class,BlockPos.class);
        static final ClassValue<Boolean> STANDARD=new ClassValue<>() {
            @Override protected Boolean computeValue(Class<?> type) {
                try {
                    return type.getMethod(BLOCK_SHAPE.getName(),BLOCK_SHAPE.getParameterTypes()).equals(BLOCK_SHAPE)
                        && type.getMethod(FLUID_SHAPE.getName(),FLUID_SHAPE.getParameterTypes()).equals(FLUID_SHAPE);
                } catch (NoSuchMethodException failure) { throw new IllegalStateException("Missing native clip methods",failure); }
            }
        };
    }

    public static BlockHitResult world(BlockHitResult local, BlockGetter access, ClipContext context) {
        if (!(access instanceof ClientLevel level) || !Features.SPACE || !BlockBoxWorldStore.hasSessions()
                || ModernTerrain.delegatedPick.get()==context
                || !Native.STANDARD.get(context.getClass())) return local;
        var box=ModernTerrain.session(level);
        if (box==null || !box.live() || box.archived()) return local;
        var from=context.getFrom();
        var to=context.getTo();
        if (!Double.isFinite(from.lengthSqr()+to.lengthSqr()) || from.equals(to)) return local;
        try {
            var collision=Native.COLLISION.get(context);
            var actor=collision instanceof EntityCollisionContext entity ? entity.getEntity() : null;
            if (actor==null && collision!=CollisionContext.empty()) return local;
            var block=(ClipContext.Block)Native.BLOCK.get(context);
            var fluid=(ClipContext.Fluid)Native.FLUID.get(context);
            var nearest=ModernTerrain.mergeClip(local,level,context,actor,block,fluid,true);
            var watch=SpaceTracking.active;
            if (watch!=null && watch.manifest()==box.manifest()) {
                // A remote outline of our own material is only a projection. Once
                // the native chunk and pose are resident, use the client's shape.
                if (nearest instanceof MovingPlots.SpaceHit hit && hit.materialHere
                        && watch.views().pose(watch.manifest().layoutRevision(),hit.space)!=null
                        && SpaceClient.get(level.getChunkSource(),hit.getBlockPos().getX()>>4,hit.getBlockPos().getZ()>>4)!=null)
                    nearest=local;
                nearest=grids(level,watch,context,block,fluid,nearest);
            }
            if (nearest instanceof MovingPlots.SpaceHit) Count.SPACE_WORLD_RAY_SELECTED.hit();
            return nearest;
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot read native clip context",failure); }
    }

    private static BlockHitResult grids(ClientLevel level,SpaceTracking.Watch watch,ClipContext original,
                                        ClipContext.Block block,ClipContext.Fluid fluid,BlockHitResult nearest) {
        var from=original.getFrom();
        var to=original.getTo();
        double limit=nearest.getType()==HitResult.Type.BLOCK ? from.distanceToSqr(nearest.getLocation()) : Double.POSITIVE_INFINITY;
        for (var entry:watch.grids().entrySet()) {
            var id=entry.getKey();
            var pose=watch.views().pose(watch.manifest().layoutRevision(),id);
            if (pose==null) continue;
            var a=pose.local(from.x,from.y,from.z);
            var b=pose.local(to.x,to.y,to.z);
            var bounds=entry.getValue();
            if (Math.max(a.x(),b.x())<bounds.minX || Math.min(a.x(),b.x())>bounds.maxX
                    || Math.max(a.y(),b.y())<bounds.minY || Math.min(a.y(),b.y())>bounds.maxY
                    || Math.max(a.z(),b.z())<bounds.minZ || Math.min(a.z(),b.z())>bounds.maxZ) continue;
            // Delegate shape evaluation to the original collision context. This
            // filtered context is not eligible for a second independent clip.
            var hit=level.clip(new ClipContext(new Vec3(a.x(),a.y(),a.z()),new Vec3(b.x(),b.y(),b.z()),block,fluid,null) {
                private boolean includes(BlockPos pos) {
                    return watch.owns(pos) && id.equals(watch.manifest().boundSpace(pos.asLong()))
                        && SpaceClient.get(level.getChunkSource(),pos.getX()>>4,pos.getZ()>>4)!=null;
                }
                @Override public VoxelShape getBlockShape(BlockState state,BlockGetter world,BlockPos pos) {
                    return includes(pos) ? original.getBlockShape(state,world,pos) : Shapes.empty();
                }
                @Override public VoxelShape getFluidShape(FluidState state,BlockGetter world,BlockPos pos) {
                    return includes(pos) ? original.getFluidShape(state,world,pos) : Shapes.empty();
                }
            });
            if (hit.getType()!=HitResult.Type.BLOCK) continue;
            var at=hit.getLocation();
            var mapped=pose.global(at.x,at.y,at.z);
            var physical=new Vec3(mapped.x(),mapped.y(),mapped.z());
            double distance=from.distanceToSqr(physical);
            if (distance>=limit) continue;
            nearest=new MovingPlots.SpaceHit(id,hit,physical,true);
            limit=distance;
        }
        return nearest;
    }
}
