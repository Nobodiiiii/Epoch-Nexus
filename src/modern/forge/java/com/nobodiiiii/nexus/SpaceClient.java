package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.SpaceCellViews.Pose;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Extra columns of the native ClientLevel. Keep them outside the view-distance
 * ring (where an unrelated nearby chunk would have the same array index). */
public final class SpaceClient {
    private SpaceClient() {}
    private static final Map<Long,LevelChunk> loaded=new ConcurrentHashMap<>();

    public static LevelChunk get(ClientChunkCache cache,int x,int z) {
        if (loaded.isEmpty()) return null;
        var chunk=loaded.get(ChunkPos.asLong(x,z));
        return chunk!=null && cache.getLevel()==chunk.getLevel() ? chunk : null;
    }

    public static LevelChunk replace(ClientChunkCache cache,int x,int z,FriendlyByteBuf data,CompoundTag height,
                                      Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> tags) {
        var watch=SpaceTracking.active;
        long key=ChunkPos.asLong(x,z);
        if (watch==null || !watch.columns().containsKey(key) || !(cache.getLevel() instanceof ClientLevel level)
                || level!=Minecraft.getInstance().level || watch.server()!=Minecraft.getInstance().getSingleplayerServer()
                || level.dimension()!=ClientLevel.OVERWORLD) return null;
        var chunk=get(cache,x,z);
        if (chunk==null) {
            chunk=new LevelChunk(level,new ChunkPos(x,z));
            loaded.put(key,chunk);
        }
        chunk.replaceWithPacketData(data,height,tags);
        level.onChunkLoaded(chunk.getPos());
        ForgeBindings.spaceLoaded(chunk);
        Count.SPACE_CLIENT_CHUNK.hit();
        return chunk;
    }

    public static void drop(ClientChunkCache cache,int x,int z) {
        var chunk=get(cache,x,z);
        if (chunk!=null) unload(chunk);
    }

    static void close(Object world) {
        if (world instanceof ClientLevel level)
            for (var chunk:loaded.values()) if (chunk.getLevel()==level) unload(chunk);
    }

    private static void unload(LevelChunk chunk) {
        if (!loaded.remove(chunk.getPos().toLong(),chunk)) return;
        ForgeBindings.spaceUnloaded(chunk);
        ((ClientLevel)chunk.getLevel()).unload(chunk);
    }

    private static SpaceTracking.Watch current(ClientLevel level) {
        var watch=SpaceTracking.active;
        if (watch==null || level==null || level.dimension()!=ClientLevel.OVERWORLD) return null;
        var mc=Minecraft.getInstance();
        return mc.level==level && mc.getSingleplayerServer()==watch.server() ? watch : null;
    }

    public static void render(PoseStack stack,float partial,Camera nativeCamera,Frustum frustum) {
        if (loaded.isEmpty()) return;
        var mc=Minecraft.getInstance();
        var watch=current(mc.level);
        if (watch==null) return;
        var camera=nativeCamera.getPosition();
        for (var chunk:loaded.values()) {
            if (chunk.getLevel()!=mc.level || chunk.getBlockEntities().isEmpty()) continue;
            var id=watch.columns().get(chunk.getPos().toLong());
            var pose=watch.views().pose(watch.manifest().layoutRevision(),id);
            if (pose==null) continue;
            var eye=pose.local(camera.x,camera.y,camera.z);
            var local=new Vec3(eye.x(),eye.y(),eye.z());
            for (var tile:chunk.getBlockEntities().values()) {
                if (tile.isRemoved() || !watch.owns(tile.getBlockPos()) || !tile.getType().isValid(tile.getBlockState())) continue;
                renderTile(stack,partial,frustum,mc,tile,pose,local);
            }
        }
    }

    private static <T extends BlockEntity> void renderTile(PoseStack stack,float partial,Frustum frustum,
                                                          Minecraft mc,T tile,Pose pose,Vec3 eye) {
        var renderer=mc.getBlockEntityRenderDispatcher().getRenderer(tile);
        if (renderer==null || !renderer.shouldRender(tile,eye)) return;
        var bounds=tile.getRenderBoundingBox();
        if (bounds!=net.minecraftforge.common.extensions.IForgeBlockEntity.INFINITE_EXTENT_AABB) {
            var center=bounds.getCenter();
            var p=pose.global(center.x,center.y,center.z);
            double size=Math.sqrt(Mth.square(bounds.getXsize()*pose.sx())+Mth.square(bounds.getYsize()*pose.sy())
                +Mth.square(bounds.getZsize()*pose.sz()));
            if (!frustum.isVisible(AABB.ofSize(new Vec3(p.x(),p.y(),p.z()),size,size,size))) return;
        }
        var pos=tile.getBlockPos();
        var at=pose.global(pos.getX()+.5,pos.getY()+.5,pos.getZ()+.5);
        int light=LevelRenderer.getLightColor(mc.level,tile.getBlockState(),
            new BlockPos(Mth.floor(at.x()),Mth.floor(at.y()),Mth.floor(at.z())));
        stack.pushPose();
        try {
            stack.mulPose(ForgeBindings.spaceRotation((float)pose.qx(),(float)pose.qy(),(float)pose.qz(),(float)pose.qw()));
            stack.scale((float)pose.sx(),(float)pose.sy(),(float)pose.sz());
            stack.translate(pos.getX()-eye.x,pos.getY()-eye.y,pos.getZ()-eye.z);
            var buffers=ZoneRenderCapture.ownedBlockActorBuffers(mc.renderBuffers().bufferSource(),tile);
            renderer.render(tile,partial,stack,buffers,light,OverlayTexture.NO_OVERLAY);
            Count.SPACE_CLIENT_TILE.hit();
        } finally { stack.popPose(); }
    }

    /** Same sample density as the native sub-level pass. Split by resident
     * nonempty sections and let ClientLevel issue both block and fluid callbacks. */
    public static void animate(Block marker,ClientLevel level,int x,int y,int z) {
        if (loaded.isEmpty()) return;
        var watch=current(level);
        if (watch==null) return;
        var random=ForgeBindings.spaceRandom();
        var pos=new BlockPos.MutableBlockPos();
        for (var chunk:loaded.values()) {
            if (chunk.getLevel()!=level) continue;
            var column=chunk.getPos();
            var pose=watch.logical(watch.columns().get(column.toLong()));
            if (pose==null) continue;
            var local=pose.local(x,y,z);
            int cx=Mth.floor(local.x()),cy=Mth.floor(local.y()),cz=Mth.floor(local.z());
            int x0=Math.max(cx-16,column.getMinBlockX()), x1=Math.min(cx+16,column.getMaxBlockX());
            int z0=Math.max(cz-16,column.getMinBlockZ()), z1=Math.min(cz+16,column.getMaxBlockZ());
            if (x0>x1 || z0>z1) continue;
            for (int i=0;i<chunk.getSectionsCount();i++) {
                if (chunk.getSection(i).hasOnlyAir()) continue;
                int base=chunk.getSectionYFromSectionIndex(i)<<4;
                int y0=Math.max(cy-16,base), y1=Math.min(cy+16,base+15);
                if (y0>y1) continue;
                int volume=(x1-x0+1)*(y1-y0+1)*(z1-z0+1);
                int samples=Mth.floor(667f*volume/32768f+random.nextFloat());
                for (int j=0;j<samples;j++) {
                    int bx=Mth.randomBetweenInclusive(random,x0,x1), by=Mth.randomBetweenInclusive(random,y0,y1);
                    int bz=Mth.randomBetweenInclusive(random,z0,z1);
                    if (!watch.owns(pos.set(bx,by,bz))) continue;
                    level.doAnimateTick(bx,by,bz,1,random,marker,pos);
                    Count.SPACE_CLIENT_ANIMATE.hit();
                }
            }
        }
    }

    private static Pose logical(double x,double z) {
        if (loaded.isEmpty()) return null;
        var watch=current(Minecraft.getInstance().level);
        return watch==null ? null : watch.logical(watch.space(Mth.floor(x),Mth.floor(z)));
    }

    public static double particleDistance(Vec3 eye,double x,double y,double z) {
        var pose=logical(x,z);
        if (pose==null) return eye.distanceToSqr(x,y,z);
        var p=pose.global(x,y,z);
        return eye.distanceToSqr(p.x(),p.y(),p.z());
    }

    // The provider has already chosen its position and velocity. Transform
    // those actual values, never the factory arguments (which can encode colour).
    private static final class ParticleFields {
        static final Field X0=field("f_107209_"),Y0=field("f_107210_"),Z0=field("f_107211_");
        static final Field DX=field("f_107215_"),DY=field("f_107216_"),DZ=field("f_107217_");
        private static Field field(String id) { return ObfuscationReflectionHelper.findField(Particle.class,id); }
    }

    static boolean particle(Particle particle) {
        if (loaded.isEmpty()) return false;
        try {
            var pos=ForgeBindings.particlePosition(particle);
            var pose=logical(pos.x,pos.z);
            if (pose==null) return false;
            var p=pose.global(pos.x,pos.y,pos.z);
            var prev=pose.global(ParticleFields.X0.getDouble(particle),ParticleFields.Y0.getDouble(particle),
                ParticleFields.Z0.getDouble(particle));
            var v=pose.normal(ParticleFields.DX.getDouble(particle),ParticleFields.DY.getDouble(particle),
                ParticleFields.DZ.getDouble(particle));
            particle.setPos(p.x(),p.y(),p.z());
            ParticleFields.X0.setDouble(particle,prev.x());
            ParticleFields.Y0.setDouble(particle,prev.y());
            ParticleFields.Z0.setDouble(particle,prev.z());
            particle.setParticleSpeed(v.x(),v.y(),v.z());
            Count.SPACE_CLIENT_PARTICLE.hit();
            return true;
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot transform particle",failure); }
    }
}
