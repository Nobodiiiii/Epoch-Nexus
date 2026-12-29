package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.SpaceCellViews.Pose;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.particle.EntityFX;
import static org.lwjgl.opengl.GL11.*;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S23PacketBlockChange;
import net.minecraft.network.play.server.S21PacketChunkData;
import net.minecraft.network.play.server.S26PacketMapChunkBulk;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.world.chunk.Chunk;
import java.util.*;

/** The native client usually watches only the physical camera. Extend that same
 * client's chunk stream to owned storage columns, never the other game's client. */
final class LegacySpaceClient {
    private final LegacyBox box;
    private final Map<ChunkKey,Chunk> sent=new HashMap<>();
    private final Set<Long> updates=new LinkedHashSet<>();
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

    // WorldManager also marks same-state changes originating in a tile.
    static void updated(Object world,int x,int y,int z) {
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || box.spaces.client.sent.isEmpty()) return;
        if (LegacyTerrainAccess.valid(x,y,z) && box.spaces.client.sent.containsKey(new ChunkKey(x>>4,z>>4)))
            box.spaces.client.updates.add(ZoneCells.pack(x,y,z));
    }

    private Chunk serverChunk(ChunkKey key) {
        return (Chunk)box.world.theChunkProviderServer.loadedChunkHashMap.getValueByKey(
            net.minecraft.world.ChunkCoordIntPair.chunkXZ2Int(key.x,key.z));
    }

    private boolean watched(ChunkKey key) {
        return box.world.getPlayerManager().isPlayerWatchingChunk(player,key.x,key.z);
    }

    private void unload(ChunkKey key) {
        if (player!=null && player==box.owner.resident() && !watched(key))
            player.playerNetServerHandler.sendPacket(new S21PacketChunkData(sent.get(key),true,0));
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
        if (player==null || player.playerNetServerHandler==null || !player.playerNetServerHandler.netManager.isLocalChannel()) return;
        // Isolated storage chunks need not be populated terrain. Never request
        // generation or add the player to the distant mob-spawning perimeter.
        sent.entrySet().removeIf(entry->{
            ChunkKey key=entry.getKey();
            if (watched(key)) return true;
            Set<ChunkKey> grid=grids.get(space(key.x<<4,key.z<<4));
            if (grid!=null && grid.contains(key)
                    && serverChunk(key)==entry.getValue()) return false;
            unload(key);
            return true;
        });
        if (!updates.isEmpty()) {
            Set<Long> batch=new LinkedHashSet<>(updates);
            updates.clear();
            for (long pos:batch) {
                int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
                Chunk chunk=sent.get(new ChunkKey(x>>4,z>>4));
                if (chunk==null) continue;
                player.playerNetServerHandler.sendPacket(new S23PacketBlockChange(x,y,z,box.world));
                sendTile(chunk.getTileEntityUnsafe(x&15,y,z&15));
            }
        }
        for (Set<ChunkKey> grid:grids.values()) for (ChunkKey key:grid) {
            if (sent.containsKey(key) || watched(key)) continue;
            Chunk chunk=serverChunk(key);
            if (chunk==null) continue;
            // Vanilla uses a bulk packet even for one new column. S21 with
            // a zero section mask would instead unload an empty storage column.
            player.playerNetServerHandler.sendPacket(new S26PacketMapChunkBulk(Collections.singletonList(chunk)));
            sent.put(key,chunk);
            for (Object tile:chunk.chunkTileEntityMap.values()) sendTile((TileEntity)tile);
        }
    }

    private void sendTile(TileEntity tile) {
        if (tile==null || tile.isInvalid()) return;
        Packet packet=tile.getDescriptionPacket();
        if (packet!=null) player.playerNetServerHandler.sendPacket(packet);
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
        if (client==null || chunk.worldObj!=client.box.owner.runtime.mc.theWorld) return;
        Set<ChunkKey> grid=client.grids.get(client.space(chunk.xPosition<<4,chunk.zPosition<<4));
        if (grid!=null && grid.contains(new ChunkKey(chunk.xPosition,chunk.zPosition))) Count.SPACE_CLIENT_CHUNK.hit();
    }

    private static boolean visible(ICamera camera,Pose pose,TileEntity tile) {
        AxisAlignedBB bounds=tile.getRenderBoundingBox();
        if (bounds==TileEntity.INFINITE_EXTENT_AABB) return true;
        Vector p=pose.global((bounds.minX+bounds.maxX)*0.5,(bounds.minY+bounds.maxY)*0.5,(bounds.minZ+bounds.maxZ)*0.5);
        double dx=(bounds.maxX-bounds.minX)*pose.sx(),dy=(bounds.maxY-bounds.minY)*pose.sy(),
            dz=(bounds.maxZ-bounds.minZ)*pose.sz();
        double r=Math.sqrt(dx*dx+dy*dy+dz*dz)*0.5;
        return camera.isBoundingBoxInFrustum(AxisAlignedBB.getBoundingBox(p.x()-r,p.y()-r,p.z()-r,p.x()+r,p.y()+r,p.z()+r));
    }

    /** Called just after the native TESR loop in each render pass. Use a
     * local camera for both the dispatcher's distance test and its draw origin. */
    static void render(ICamera camera,float partial) {
        LegacySpaceClient client=current();
        if (client==null) return;
        TileEntityRendererDispatcher dispatcher=TileEntityRendererDispatcher.instance;
        int pass=net.minecraftforge.client.MinecraftForgeClient.getRenderPass();
        WorldClient world=client.box.owner.runtime.mc.theWorld;
        if (dispatcher.field_147550_f!=world) return;
        for (Map.Entry<UUID,Set<ChunkKey>> entry:client.grids.entrySet()) {
            Pose pose=client.box.spaces.pose(entry.getKey(),true);
            if (pose==null) continue;
            double x=TileEntityRendererDispatcher.staticPlayerX,y=TileEntityRendererDispatcher.staticPlayerY,
                z=TileEntityRendererDispatcher.staticPlayerZ,ex=dispatcher.field_147560_j,ey=dispatcher.field_147561_k,ez=dispatcher.field_147558_l;
            Vector origin=pose.local(x,y,z),eye=pose.local(ex,ey,ez);
            glPushMatrix();
            try {
                double sin=Math.sqrt(pose.qx()*pose.qx()+pose.qy()*pose.qy()+pose.qz()*pose.qz());
                if (sin>0) glRotated(Math.toDegrees(2*Math.atan2(sin,pose.qw())),pose.qx()/sin,pose.qy()/sin,pose.qz()/sin);
                glScaled(pose.sx(),pose.sy(),pose.sz());
                TileEntityRendererDispatcher.staticPlayerX=origin.x();
                TileEntityRendererDispatcher.staticPlayerY=origin.y();
                TileEntityRendererDispatcher.staticPlayerZ=origin.z();
                dispatcher.field_147560_j=eye.x(); dispatcher.field_147561_k=eye.y(); dispatcher.field_147558_l=eye.z();
                for (ChunkKey column:entry.getValue()) {
                    Chunk chunk=world.getChunkProvider().provideChunk(column.x,column.z);
                    if (!chunk.isChunkLoaded) continue;
                    for (Object value:chunk.chunkTileEntityMap.values()) {
                        TileEntity tile=(TileEntity)value;
                        if (tile.isInvalid() || !client.box.owns(tile.xCoord,tile.yCoord,tile.zCoord)
                                || dispatcher.getSpecialRenderer(tile)==null || !tile.shouldRenderInPass(pass)
                                || !visible(camera,pose,tile)) continue;
                        dispatcher.renderTileEntity(tile,partial);
                        Count.SPACE_CLIENT_TILE.hit();
                    }
                }
            } finally {
                TileEntityRendererDispatcher.staticPlayerX=x;
                TileEntityRendererDispatcher.staticPlayerY=y;
                TileEntityRendererDispatcher.staticPlayerZ=z;
                dispatcher.field_147560_j=ex; dispatcher.field_147561_k=ey; dispatcher.field_147558_l=ez;
                glPopMatrix();
            }
        }
    }

    /** Same local sampling density as a physical sub-level. Only the block
     * implementation decides which effects, if any, to emit at a sampled cell. */
    public static void animate() {
        LegacySpaceClient client=current();
        if (client==null) return;
        Minecraft mc=client.box.owner.runtime.mc;
        WorldClient world=mc.theWorld;
        Random random=world.rand;
        for (Map.Entry<UUID,Set<ChunkKey>> entry:client.grids.entrySet()) {
            Pose pose=client.box.spaces.pose(entry.getKey(),false);
            if (pose==null) continue;
            Vector center=pose.local(mc.thePlayer.posX,mc.thePlayer.posY,mc.thePlayer.posZ);
            int x=MathHelper.floor_double(center.x()),y=MathHelper.floor_double(center.y()),z=MathHelper.floor_double(center.z());
            // WorldClient.doVoidFogParticles uses a triangular distribution with
            // a separate RNG for native randomDisplayTick callbacks.
            Random effects=new Random();
            for (int i=0;i<1000;i++) {
                int bx=x+random.nextInt(16)-random.nextInt(16),by=y+random.nextInt(16)-random.nextInt(16),
                    bz=z+random.nextInt(16)-random.nextInt(16);
                if (!LegacyTerrainAccess.valid(bx,by,bz) || !client.box.owns(bx,by,bz)
                        || !entry.getKey().equals(client.space(bx,bz))
                        || !world.getChunkProvider().provideChunk(bx>>4,bz>>4).isChunkLoaded) continue;
                Block block=world.getBlock(bx,by,bz);
                if (block.getMaterial()==net.minecraft.block.material.Material.air) continue;
                block.randomDisplayTick(world,bx,by,bz,effects);
                Count.SPACE_CLIENT_ANIMATE.hit();
            }
        }
    }

    private static Pose emission(double x,double z) {
        LegacySpaceClient client=current();
        return client==null ? null : client.box.spaces.pose(client.space(MathHelper.floor_double(x),MathHelper.floor_double(z)),false);
    }

    /** Only the physical position participates in the server's delivery radius.
     * The packet and particle factory still describe native storage coordinates. */
    public static double packetDistance(double original,Object eye,double x,double y,double z,Object world,Object packet) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && !box.spaces.client.grids.isEmpty()) {
            Pose pose=box.spaces.pose(box.spaces.client.space(MathHelper.floor_double(x),MathHelper.floor_double(z)),false);
            if (pose!=null) {
                box.spaces.client.particleOrigins.put(packet,new Vector(x,y,z));
                Vector at=pose.global(x,y,z);
                ChunkCoordinates pos=(ChunkCoordinates)eye;
                double dx=at.x()-pos.posX,dy=at.y()-pos.posY,dz=at.z()-pos.posZ;
                return dx*dx+dy*dy+dz*dz;
            }
        }
        return original;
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
        Entity camera=Minecraft.getMinecraft().renderViewEntity;
        return camera.getDistanceSq(point.x(),point.y(),point.z());
    }

    // Only transform a constructed particle. Factory arguments can be colors or sizes.
    static void born(Object value) {
        LegacySpaceClient client=current();
        if (value==null || client==null) return;
        EntityFX particle=(EntityFX)value;
        Pose pose=client.box.spaces.pose(client.space(MathHelper.floor_double(particle.posX),
            MathHelper.floor_double(particle.posZ)),false);
        if (pose==null) return;
        Vector at=pose.global(particle.posX,particle.posY,particle.posZ);
        Vector previous=pose.global(particle.prevPosX,particle.prevPosY,particle.prevPosZ);
        Vector last=pose.global(particle.lastTickPosX,particle.lastTickPosY,particle.lastTickPosZ);
        Vector motion=pose.normal(particle.motionX,particle.motionY,particle.motionZ);
        particle.setPosition(at.x(),at.y(),at.z());
        particle.prevPosX=previous.x(); particle.prevPosY=previous.y(); particle.prevPosZ=previous.z();
        particle.lastTickPosX=last.x(); particle.lastTickPosY=last.y(); particle.lastTickPosZ=last.z();
        particle.motionX=motion.x(); particle.motionY=motion.y(); particle.motionZ=motion.z();
        client.box.owner.runtime.frames.spaceParticle(particle);
        Count.SPACE_CLIENT_PARTICLE.hit();
    }
}
