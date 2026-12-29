package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.SpaceCellViews.Pose;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.SPacketBlockChange;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.network.play.server.SPacketUnloadChunk;
import net.minecraft.network.play.server.SPacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.lwjgl.util.vector.Quaternion;

import java.lang.reflect.Field;
import java.util.*;

/** The native client usually watches only the physical camera. Extend that same
 * client's chunk stream to owned storage columns, never the other game's client. */
final class LegacySpaceClient {
    private final LegacyBox box;
    private final Map<ChunkKey,Chunk> sent=new HashMap<>();
    private final Set<BlockPos> updates=new LinkedHashSet<>();
    // A local play connection delivers this very packet object. Its vanilla
    // getters widen floats that have already lost sub-block positions at 20M.
    private final Map<Object,Vector> particleOrigins=Collections.synchronizedMap(new WeakHashMap<>());
    private EntityPlayerMP player;
    private long layout=-1,geometry=-1;
    private volatile Map<UUID,Set<ChunkKey>> grids=Collections.emptyMap();

    LegacySpaceClient(LegacyBox box) { this.box=box; }

    private void rebuild(BlockBoxManifest manifest) {
        Map<UUID,Set<ChunkKey>> next=new HashMap<>();
        manifest.spaces().forEach((key,id)->{
            if (!box.owns(key)) return;
            int x=ZoneCells.x(key),z=ZoneCells.z(key);
            next.computeIfAbsent(id,k->new HashSet<>()).add(new ChunkKey(x>>4,z>>4));
        });
        for (ZoneBounds part:manifest.bounds().terrain().parts()) {
            if (part.plotId()==null) continue;
            for (ChunkKey column:part.columns())
                if (box.special() || !manifest.bounds().solidColumnAt(column.x,column.z))
                    next.computeIfAbsent(part.plotId(),k->new HashSet<>()).add(column);
        }
        if (!next.isEmpty()) {
            List<String> missing=new ArrayList<>();
            for (String name:new String[]{"Updated","Render","Animate","Distance","PacketDistance","PacketCoordinate","Born"})
                if (!LegacyTransformer.injected("LegacyNative.space"+name)) missing.add(name);
            for (String name:new String[]{"clip","rayOrigin","rayCell","worldRay","blockPoint","pickTarget"})
                if (!LegacyTransformer.injected("LegacyTerrainAccess."+name)) missing.add(name);
            if (!missing.isEmpty()) box.owner.runtime.bridge().diagnostics.put("spaceClientMissingHooks",missing.toString());
            else box.owner.runtime.bridge().diagnostics.remove("spaceClientMissingHooks");
        }
        grids=next;
        layout=manifest.layoutRevision();
        geometry=manifest.geometryRevision();
    }

    // ServerWorldEventHandler marks the same positions for PlayerChunkMap.
    // This includes same-state updates that never call Chunk.setBlockState.
    public static void updated(Object world,Object position) {
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || box.spaces.client.sent.isEmpty()) return;
        BlockPos pos=(BlockPos)position;
        if (LegacyTerrainAccess.valid(pos) && box.spaces.client.sent.containsKey(new ChunkKey(pos.getX()>>4,pos.getZ()>>4)))
            box.spaces.client.updates.add(pos.toImmutable());
    }

    private boolean watched(ChunkKey key) {
        return box.world.getPlayerChunkMap().isPlayerWatchingChunk(player,key.x,key.z);
    }

    private void unload(ChunkKey key) {
        if (player!=null && player==box.owner.resident() && !watched(key))
            player.connection.sendPacket(new SPacketUnloadChunk(key.x,key.z));
    }

    void close() {
        sent.keySet().forEach(this::unload);
        sent.clear();
        updates.clear();
        particleOrigins.clear();
        player=null;
    }

    void publish(BlockBoxManifest manifest) {
        if (layout!=manifest.layoutRevision() || geometry!=manifest.geometryRevision()) rebuild(manifest);
        if (grids.isEmpty()) {
            if (player!=null) close();
            return;
        }
        EntityPlayerMP resident=box.owner.resident();
        if (resident!=player) {
            close();
            player=resident;
        }
        if (player==null || player.connection==null || !player.connection.netManager.isLocalChannel()) return;
        // Isolated storage chunks need not be populated terrain. Never request
        // generation or add the player to the distant mob-spawning perimeter.
        sent.entrySet().removeIf(entry->{
            ChunkKey key=entry.getKey();
            if (watched(key)) return true;
            Set<ChunkKey> grid=grids.get(space(key.x<<4,key.z<<4));
            if (grid!=null && grid.contains(key)
                    && box.world.getChunkProvider().getLoadedChunk(key.x,key.z)==entry.getValue()) return false;
            unload(key);
            return true;
        });
        if (!updates.isEmpty()) {
            Set<BlockPos> batch=new LinkedHashSet<>(updates);
            updates.clear();
            for (BlockPos pos:batch) {
                Chunk chunk=sent.get(new ChunkKey(pos.getX()>>4,pos.getZ()>>4));
                if (chunk==null) continue;
                player.connection.sendPacket(new SPacketBlockChange(box.world,pos));
                TileEntity tile=chunk.getTileEntity(pos,Chunk.EnumCreateEntityType.CHECK);
                if (tile==null || tile.isInvalid()) continue;
                SPacketUpdateTileEntity packet=tile.getUpdatePacket();
                if (packet!=null) player.connection.sendPacket(packet);
            }
        }
        for (Set<ChunkKey> grid:grids.values()) for (ChunkKey key:grid) {
            if (sent.containsKey(key) || watched(key)) continue;
            Chunk chunk=box.world.getChunkProvider().getLoadedChunk(key.x,key.z);
            if (chunk==null) continue;
            player.connection.sendPacket(new SPacketChunkData(chunk,65535));
            sent.put(key,chunk);
        }
    }

    private UUID space(int x,int z) {
        UUID id=box.spaces.column(x,z);
        return id!=null ? id : box.manifest().bounds().storageSpace(x>>4,z>>4);
    }

    boolean nativeColumn(int x,int y,int z) {
        return !grids.isEmpty() && space(x,z)!=null && box.owns(x,y,z);
    }

    private static LegacySpaceClient current() {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyBox box=server==null ? null : server.box;
        if (box==null || box.spaces.client.grids.isEmpty() || box.archived()
                || !LegacyBindings.inOverworld(server.runtime.mc)) return null;
        return box.spaces.client;
    }

    static void loaded(Chunk chunk) {
        LegacySpaceClient client=current();
        if (client==null || chunk.getWorld()!=client.box.owner.runtime.mc.world) return;
        Set<ChunkKey> grid=client.grids.get(client.space(chunk.x<<4,chunk.z<<4));
        if (grid!=null && grid.contains(new ChunkKey(chunk.x,chunk.z))) Count.SPACE_CLIENT_CHUNK.hit();
    }

    private static boolean visible(ICamera camera,Pose pose,TileEntity tile) {
        AxisAlignedBB bounds=tile.getRenderBoundingBox();
        if (bounds==TileEntity.INFINITE_EXTENT_AABB) return true;
        Vec3d center=bounds.getCenter();
        Vector p=pose.global(center.x,center.y,center.z);
        double dx=(bounds.maxX-bounds.minX)*pose.sx(),dy=(bounds.maxY-bounds.minY)*pose.sy(),
            dz=(bounds.maxZ-bounds.minZ)*pose.sz();
        double r=Math.sqrt(dx*dx+dy*dy+dz*dz)*0.5;
        return camera.isBoundingBoxInFrustum(new AxisAlignedBB(p.x()-r,p.y()-r,p.z()-r,p.x()+r,p.y()+r,p.z()+r));
    }

    /** Called just after Forge's native TESR batch in each render pass. Use a
     * local camera for both the dispatcher's distance test and its draw origin. */
    static void render(ICamera camera,float partial) {
        LegacySpaceClient client=current();
        if (client==null) return;
        TileEntityRendererDispatcher dispatcher=TileEntityRendererDispatcher.instance;
        int pass=net.minecraftforge.client.MinecraftForgeClient.getRenderPass();
        WorldClient world=client.box.owner.runtime.mc.world;
        if (dispatcher.world!=world) return;
        for (Map.Entry<UUID,Set<ChunkKey>> entry:client.grids.entrySet()) {
            Pose pose=client.box.spaces.pose(entry.getKey(),true);
            if (pose==null) continue;
            double x=TileEntityRendererDispatcher.staticPlayerX,y=TileEntityRendererDispatcher.staticPlayerY,
                z=TileEntityRendererDispatcher.staticPlayerZ,ex=dispatcher.entityX,ey=dispatcher.entityY,ez=dispatcher.entityZ;
            Vector origin=pose.local(x,y,z),eye=pose.local(ex,ey,ez);
            GlStateManager.pushMatrix();
            try {
                GlStateManager.rotate(new Quaternion((float)pose.qx(),(float)pose.qy(),(float)pose.qz(),(float)pose.qw()));
                GlStateManager.scale(pose.sx(),pose.sy(),pose.sz());
                TileEntityRendererDispatcher.staticPlayerX=origin.x();
                TileEntityRendererDispatcher.staticPlayerY=origin.y();
                TileEntityRendererDispatcher.staticPlayerZ=origin.z();
                dispatcher.entityX=eye.x(); dispatcher.entityY=eye.y(); dispatcher.entityZ=eye.z();
                dispatcher.preDrawBatch();
                for (ChunkKey column:entry.getValue()) {
                    Chunk chunk=world.getChunkProvider().getLoadedChunk(column.x,column.z);
                    if (chunk==null) continue;
                    for (TileEntity tile:chunk.getTileEntityMap().values()) {
                        BlockPos pos=tile.getPos();
                        if (tile.isInvalid() || !client.box.owns(pos.getX(),pos.getY(),pos.getZ())
                                || dispatcher.getRenderer(tile)==null || !tile.shouldRenderInPass(pass)
                                || !visible(camera,pose,tile)) continue;
                        dispatcher.render(tile,partial,-1);
                        Count.SPACE_CLIENT_TILE.hit();
                    }
                }
                dispatcher.drawBatch(pass);
            } finally {
                TileEntityRendererDispatcher.staticPlayerX=x;
                TileEntityRendererDispatcher.staticPlayerY=y;
                TileEntityRendererDispatcher.staticPlayerZ=z;
                dispatcher.entityX=ex; dispatcher.entityY=ey; dispatcher.entityZ=ez;
                GlStateManager.popMatrix();
            }
        }
    }

    /** Same local sampling density as a physical sub-level. Only the block
     * implementation decides which effects, if any, to emit at a sampled cell. */
    public static void animate() {
        LegacySpaceClient client=current();
        if (client==null) return;
        Minecraft mc=client.box.owner.runtime.mc;
        WorldClient world=mc.world;
        Random random=world.rand;
        for (Map.Entry<UUID,Set<ChunkKey>> entry:client.grids.entrySet()) {
            Pose pose=client.box.spaces.pose(entry.getKey(),false);
            if (pose==null) continue;
            Vector center=pose.local(mc.player.posX,mc.player.posY,mc.player.posZ);
            int x=MathHelper.floor(center.x()),y=MathHelper.floor(center.y()),z=MathHelper.floor(center.z());
            for (ChunkKey column:entry.getValue()) {
                int x0=Math.max(x-16,column.x*16),z0=Math.max(z-16,column.z*16);
                int dx=Math.min(x+16,column.x*16+15)-x0+1,dz=Math.min(z+16,column.z*16+15)-z0+1;
                if (dx<=0 || dz<=0) continue;
                Chunk chunk=world.getChunkProvider().getLoadedChunk(column.x,column.z);
                if (chunk==null) continue;
                for (ExtendedBlockStorage section:chunk.getBlockStorageArray()) {
                    if (section==Chunk.NULL_BLOCK_STORAGE || section.isEmpty()) continue;
                    int y0=Math.max(y-16,section.getYLocation());
                    int dy=Math.min(y+16,section.getYLocation()+15)-y0+1;
                    if (dy<=0) continue;
                    int samples=(int)(667f*dx*dy*dz/32768f+random.nextFloat());
                    for (int i=0;i<samples;i++) {
                        BlockPos pos=new BlockPos(x0+random.nextInt(dx),y0+random.nextInt(dy),z0+random.nextInt(dz));
                        if (!client.box.owns(pos.getX(),pos.getY(),pos.getZ())) continue;
                        IBlockState state=world.getBlockState(pos);
                        state.getBlock().randomDisplayTick(state,world,pos,random);
                        Count.SPACE_CLIENT_ANIMATE.hit();
                    }
                }
            }
        }
    }

    private static Pose emission(double x,double z) {
        LegacySpaceClient client=current();
        return client==null ? null : client.box.spaces.pose(client.space(MathHelper.floor(x),MathHelper.floor(z)),false);
    }

    /** Only the physical position participates in the server's delivery radius.
     * The packet and particle factory still describe native storage coordinates. */
    public static double packetDistance(Object eye,double x,double y,double z,Object world,Object player,Object packet) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && !box.spaces.client.grids.isEmpty()) {
            Pose pose=box.spaces.pose(box.spaces.client.space(MathHelper.floor(x),MathHelper.floor(z)),false);
            if (pose!=null) {
                if (player==box.spaces.client.player && packet instanceof net.minecraft.network.play.server.SPacketParticles)
                    box.spaces.client.particleOrigins.put(packet,new Vector(x,y,z));
                Vector at=pose.global(x,y,z);
                return ((BlockPos)eye).distanceSq(at.x(),at.y(),at.z());
            }
        }
        return ((BlockPos)eye).distanceSq(x,y,z);
    }

    static double packetCoordinate(double value,Object packet,int axis) {
        LegacySpaceClient client=current();
        Vector origin=client==null ? null : client.particleOrigins.get(packet);
        if (origin==null) return value;
        return axis==0 ? origin.x() : axis==1 ? origin.y() : origin.z();
    }

    // RenderGlobal rejects distant particles before invoking the particle factory.
    public static double distance(double original,double x,double y,double z) {
        Pose pose=emission(x,z);
        if (pose==null) return original;
        Vector point=pose.global(x,y,z);
        Entity camera=Minecraft.getMinecraft().getRenderViewEntity();
        return camera.getDistanceSq(point.x(),point.y(),point.z());
    }

    private static final class Motion {
        static final Field PX=field("prevPosX","field_187123_c"),PY=field("prevPosY","field_187124_d"),
            PZ=field("prevPosZ","field_187125_e"),VX=field("motionX","field_187129_i"),
            VY=field("motionY","field_187130_j"),VZ=field("motionZ","field_187131_k");

        private static Field field(String name,String srg) {
            return net.minecraftforge.fml.relauncher.ReflectionHelper.findField(Particle.class,name,srg);
        }
    }

    // Transform the actual particle, never the factory's untyped arguments
    // (which can represent colours, sizes or other data instead of velocity).
    public static void born(Object value) {
        LegacySpaceClient client=current();
        if (value==null || client==null) return;
        Particle particle=(Particle)value;
        AxisAlignedBB box=particle.getBoundingBox();
        double x=(box.minX+box.maxX)*0.5,z=(box.minZ+box.maxZ)*0.5;
        Pose pose=client.box.spaces.pose(client.space(MathHelper.floor(x),MathHelper.floor(z)),false);
        if (pose==null) return;
        try {
            Vector at=pose.global(x,box.minY,z);
            Vector previous=pose.global(Motion.PX.getDouble(particle),Motion.PY.getDouble(particle),Motion.PZ.getDouble(particle));
            Vector motion=pose.normal(Motion.VX.getDouble(particle),Motion.VY.getDouble(particle),Motion.VZ.getDouble(particle));
            particle.setPosition(at.x(),at.y(),at.z());
            Motion.PX.setDouble(particle,previous.x()); Motion.PY.setDouble(particle,previous.y()); Motion.PZ.setDouble(particle,previous.z());
            Motion.VX.setDouble(particle,motion.x()); Motion.VY.setDouble(particle,motion.y()); Motion.VZ.setDouble(particle,motion.z());
            client.box.owner.runtime.frames.spaceParticle(particle);
            Count.SPACE_CLIENT_PARTICLE.hit();
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Cannot transform native particle motion",failure);
        }
    }
}
