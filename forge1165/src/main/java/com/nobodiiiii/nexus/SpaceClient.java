package com.nobodiiiii.nexus;

import com.mojang.blaze3d.matrix.MatrixStack;
import com.nobodiiiii.nexus.box.SpaceCellViews.Pose;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkProvider;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.tileentity.TileEntityRenderer;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.network.PacketBuffer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.*;
import net.minecraft.util.math.vector.Quaternion;
import net.minecraft.util.math.vector.Vector3d;
import net.minecraft.world.biome.BiomeContainer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/** Additional native chunks outside the view-distance ring, which would
 * otherwise replace nearby chunks sharing the same storage slot. */
public final class SpaceClient {
    private SpaceClient() {}
    private static final Map<Long,Chunk> loaded=new ConcurrentHashMap<>();

    static SpaceTracking.Watch current(ClientWorld level) {
        SpaceTracking.Watch watch=SpaceTracking.active;
        if (watch==null || level==null || level.dimension()!=ClientWorld.OVERWORLD) return null;
        Minecraft mc=Minecraft.getInstance();
        return mc.level==level && mc.getSingleplayerServer()==watch.box.owner.server ? watch : null;
    }

    public static Chunk get(ClientChunkProvider cache,int x,int z) {
        if (loaded.isEmpty()) return null;
        Chunk chunk=loaded.get(ChunkPos.asLong(x,z));
        return chunk!=null && cache.getLevel()==chunk.getLevel() ? chunk : null;
    }

    public static Chunk replace(ClientChunkProvider cache,int x,int z,BiomeContainer biomes,PacketBuffer data,
                                CompoundNBT height,int mask,boolean full) {
        SpaceTracking.Watch watch=SpaceTracking.active;
        if (watch==null || !watch.columns.containsKey(ChunkPos.asLong(x,z))) return null;
        ClientWorld level=(ClientWorld)cache.getLevel();
        if (current(level)!=watch) return null;
        Chunk chunk=get(cache,x,z);
        if (chunk==null || full) {
            if (biomes==null) return null;
            if (chunk!=null) unload(chunk);
            chunk=new Chunk(level,new ChunkPos(x,z),biomes);
            chunk.replaceWithPacketData(biomes,data,height,mask);
            loaded.put(chunk.getPos().toLong(),chunk);
        } else chunk.replaceWithPacketData(biomes,data,height,mask);
        cache.getLightEngine().enableLightSources(chunk.getPos(),true);
        ChunkSection[] sections=chunk.getSections();
        for (int y=0;y<sections.length;y++)
            cache.getLightEngine().updateSectionStatus(SectionPos.of(x,y,z),ChunkSection.isEmpty(sections[y]));
        level.onChunkLoaded(x,z);
        MinecraftForge.EVENT_BUS.post(new ChunkEvent.Load(chunk));
        Count.SPACE_CLIENT_CHUNK.hit();
        return chunk;
    }

    public static void drop(ClientChunkProvider cache,int x,int z) {
        Chunk chunk=get(cache,x,z);
        if (chunk!=null) unload(chunk);
    }

    static void close(Object level) {
        for (Chunk chunk:loaded.values()) if (chunk.getLevel()==level) unload(chunk);
    }

    private static void unload(Chunk chunk) {
        if (!loaded.remove(chunk.getPos().toLong(),chunk)) return;
        MinecraftForge.EVENT_BUS.post(new ChunkEvent.Unload(chunk));
        ((ClientWorld)chunk.getLevel()).unload(chunk);
    }

    public static void render(MatrixStack stack,float partial,ActiveRenderInfo camera,ClippingHelper frustum) {
        if (loaded.isEmpty()) return;
        Minecraft mc=Minecraft.getInstance();
        SpaceTracking.Watch watch=current(mc.level);
        if (watch==null) return;
        Vector3d at=camera.getPosition();
        for (Chunk chunk:loaded.values()) {
            if (chunk.getLevel()!=mc.level || chunk.getBlockEntities().isEmpty()) continue;
            Pose pose=watch.pose(watch.columns.get(chunk.getPos().toLong()));
            if (pose==null) continue;
            Vector p=pose.local(at.x,at.y,at.z);
            Vector3d eye=new Vector3d(p.x(),p.y(),p.z());
            for (TileEntity tile:chunk.getBlockEntities().values()) {
                if (tile.isRemoved() || tile.getLevel()!=mc.level || !watch.owns(tile.getBlockPos())
                        || !tile.getType().isValid(tile.getBlockState().getBlock())) continue;
                renderTile(stack,partial,frustum,mc,tile,pose,eye);
            }
        }
    }

    private static <T extends TileEntity> void renderTile(MatrixStack stack,float partial,ClippingHelper frustum,
                                                          Minecraft mc,T tile,Pose pose,Vector3d eye) {
        BlockPos pos=tile.getBlockPos();
        if (!Vector3d.atCenterOf(pos).closerThan(eye,tile.getViewDistance())) return;
        TileEntityRenderer<T> renderer=TileEntityRendererDispatcher.instance.getRenderer(tile);
        if (renderer==null) return;
        AxisAlignedBB bounds=tile.getRenderBoundingBox();
        if (bounds!=TileEntity.INFINITE_EXTENT_AABB) {
            Vector3d center=bounds.getCenter();
            Vector p=pose.global(center.x,center.y,center.z);
            double dx=(bounds.maxX-bounds.minX)*pose.sx(),dy=(bounds.maxY-bounds.minY)*pose.sy(),
                dz=(bounds.maxZ-bounds.minZ)*pose.sz(),r=.5*Math.sqrt(dx*dx+dy*dy+dz*dz);
            if (!frustum.isVisible(new AxisAlignedBB(p.x()-r,p.y()-r,p.z()-r,p.x()+r,p.y()+r,p.z()+r))) return;
        }
        Vector at=pose.global(pos.getX()+.5,pos.getY()+.5,pos.getZ()+.5);
        int light=WorldRenderer.getLightColor(mc.level,tile.getBlockState(),new BlockPos(at.x(),at.y(),at.z()));
        stack.pushPose();
        try {
            stack.mulPose(new Quaternion((float)pose.qx(),(float)pose.qy(),(float)pose.qz(),(float)pose.qw()));
            stack.scale((float)pose.sx(),(float)pose.sy(),(float)pose.sz());
            stack.translate(pos.getX()-eye.x,pos.getY()-eye.y,pos.getZ()-eye.z);
            renderer.render(tile,partial,stack,mc.renderBuffers().bufferSource(),light,OverlayTexture.NO_OVERLAY);
            Count.SPACE_CLIENT_TILE.hit();
        } finally { stack.popPose(); }
    }

    public static void animate(ClientWorld level,int x,int y,int z,Random random,boolean marker) {
        if (loaded.isEmpty()) return;
        SpaceTracking.Watch watch=current(level);
        if (watch==null) return;
        BlockPos.Mutable pos=new BlockPos.Mutable();
        for (Chunk chunk:loaded.values()) {
            if (chunk.getLevel()!=level) continue;
            ChunkPos column=chunk.getPos();
            Pose pose=watch.logical(watch.columns.get(column.toLong()));
            if (pose==null) continue;
            Vector local=pose.local(x,y,z);
            int cx=MathHelper.floor(local.x()),cy=MathHelper.floor(local.y()),cz=MathHelper.floor(local.z());
            int x0=Math.max(cx-16,column.getMinBlockX()),x1=Math.min(cx+16,column.getMaxBlockX());
            int z0=Math.max(cz-16,column.getMinBlockZ()),z1=Math.min(cz+16,column.getMaxBlockZ());
            if (x0>x1 || z0>z1) continue;
            ChunkSection[] sections=chunk.getSections();
            for (int i=0;i<sections.length;i++) {
                if (ChunkSection.isEmpty(sections[i])) continue;
                int y0=Math.max(cy-16,i<<4),y1=Math.min(cy+16,(i<<4)+15);
                if (y0>y1) continue;
                int volume=(x1-x0+1)*(y1-y0+1)*(z1-z0+1);
                int samples=MathHelper.floor(667f*volume/32768f+random.nextFloat());
                for (int j=0;j<samples;j++) {
                    int bx=MathHelper.nextInt(random,x0,x1),by=MathHelper.nextInt(random,y0,y1),bz=MathHelper.nextInt(random,z0,z1);
                    if (!watch.owns(pos.set(bx,by,bz))) continue;
                    level.doAnimateTick(bx,by,bz,1,random,marker,pos);
                    Count.SPACE_CLIENT_ANIMATE.hit();
                }
            }
        }
    }

    private static Pose logical(double x,double z) {
        if (loaded.isEmpty()) return null;
        SpaceTracking.Watch watch=current(Minecraft.getInstance().level);
        return watch==null ? null : watch.logical(watch.space(MathHelper.floor(x),MathHelper.floor(z)));
    }

    public static double particleDistance(Vector3d eye,double x,double y,double z) {
        Pose pose=logical(x,z);
        if (pose==null) return eye.distanceToSqr(x,y,z);
        Vector p=pose.global(x,y,z);
        return eye.distanceToSqr(p.x(),p.y(),p.z());
    }

    private static final class ParticleFields {
        static final Field X0=field("field_187123_c"),Y0=field("field_187124_d"),Z0=field("field_187125_e");
        static final Field X=field("field_187126_f"),Y=field("field_187127_g"),Z=field("field_187128_h");
        static final Field DX=field("field_187129_i"),DY=field("field_187130_j"),DZ=field("field_187131_k");
        private static Field field(String id) { return ObfuscationReflectionHelper.findField(Particle.class,id); }
    }

    // Preserve the provider's final values, including speeds chosen in the constructor.
    public static void born(Particle particle) {
        if (loaded.isEmpty() || particle==null) return;
        try {
            double x=ParticleFields.X.getDouble(particle),z=ParticleFields.Z.getDouble(particle);
            Pose pose=logical(x,z);
            if (pose==null) return;
            Vector p=pose.global(x,ParticleFields.Y.getDouble(particle),z);
            Vector prev=pose.global(ParticleFields.X0.getDouble(particle),ParticleFields.Y0.getDouble(particle),
                ParticleFields.Z0.getDouble(particle));
            Vector v=pose.normal(ParticleFields.DX.getDouble(particle),ParticleFields.DY.getDouble(particle),
                ParticleFields.DZ.getDouble(particle));
            particle.setPos(p.x(),p.y(),p.z());
            ParticleFields.X0.setDouble(particle,prev.x());
            ParticleFields.Y0.setDouble(particle,prev.y());
            ParticleFields.Z0.setDouble(particle,prev.z());
            ParticleFields.DX.setDouble(particle,v.x());
            ParticleFields.DY.setDouble(particle,v.y());
            ParticleFields.DZ.setDouble(particle,v.z());
            LegacyRuntime.current.frames.spaceParticle(particle);
            Count.SPACE_CLIENT_PARTICLE.hit();
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot transform particle",failure); }
    }
}
