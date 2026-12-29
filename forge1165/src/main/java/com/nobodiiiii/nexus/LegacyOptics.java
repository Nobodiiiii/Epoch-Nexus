package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalPage;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.block.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkRenderCache;
import net.minecraft.util.Direction;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.shapes.VoxelShape;
import net.minecraft.util.math.shapes.VoxelShapes;
import net.minecraft.world.IBlockDisplayReader;
import net.minecraft.world.LightType;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.IChunkLightProvider;
import net.minecraft.world.server.ServerWorld;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** The light worker and client mesh builders only consult published optical pages. */
public final class LegacyOptics {
    // The native save may run after the zone has already detached.
    private static final Map<ServerWorld,Set<Long>> LIT=new WeakHashMap<>();
    private LegacyOptics() {}

    static OpticalPage.Reader captureSection(LegacyMobTerrain owner,Section key) {
        if (key.y()<0 || key.y()>=16) return null;
        Chunk chunk=(Chunk)owner.resident(key);
        if (chunk==null) return null;
        ChunkSection section=chunk.getSections()[key.y()];
        if (section==null || section.isEmpty()) return OpticalPage.Reader.EMPTY;
        ServerWorld world=owner.world;
        BlockPos.Mutable pos=new BlockPos.Mutable();
        return i -> {
            BlockState state=section.getStates().get(i&15,i>>>8,(i>>>4)&15);
            if (state.isAir()) return OpticalCell.AIR;
            if (state.getBlock()==LegacyContent.PROXY) return OpticalCell.UNAVAILABLE;
            pos.set(key.blockX(i),key.blockY(i),key.blockZ(i));
            boolean shape=state.canOcclude() && state.useShapeForLightOcclusion();
            List<TerrainCell.Box> boxes=TerrainCell.EMPTY;
            if (shape) {
                VoxelShape volume=state.getOcclusionShape(world,pos);
                if (volume==VoxelShapes.block()) boxes=TerrainCell.FULL;
                else if (!volume.isEmpty()) {
                    boxes=new ArrayList<>();
                    for (AxisAlignedBB b:volume.toAabbs()) {
                        if (boxes.size()>=TerrainCell.MAX_BOXES) return OpticalCell.UNAVAILABLE;
                        boxes.add(TerrainCell.Box.of(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ));
                    }
                }
            }
            return OpticalCell.of(state.getLightBlock(world,pos),state.getLightValue(world,pos),
                state.isSolidRender(world,pos),state.isViewBlocking(world,pos),state.emissiveRendering(world,pos),
                state.getShadeBrightness(world,pos),shape,boxes,state.getMaterial().isSolid(),LegacyBlocks.meshLiquid(state));
        };
    }

    private static final class Region {
        static final Field LEVEL=NativeField.find("mesh lighting",ChunkRenderCache.class,"level","field_212408_i");
    }

    static OpticalSnapshot snapshot(Object access) {
        if (access instanceof IChunkLightProvider) access=((IChunkLightProvider)access).getLevel();
        if (access instanceof Chunk) access=((Chunk)access).getLevel();
        if (access instanceof ChunkRenderCache && Region.LEVEL!=null) {
            try { access=Region.LEVEL.get(access); }
            catch (IllegalAccessException e) { NativeField.warn("mesh lighting",e); return null; }
        }
        if (!(access instanceof World)) return null;
        World world=(World)access;
        if (world.dimension()!=World.OVERWORLD) return null;
        if (world.isClientSide) {
            Minecraft mc=Minecraft.getInstance();
            if (mc.level!=world || mc.getSingleplayerServer()==null) return null;
            world=mc.getSingleplayerServer().overworld();
        }
        OpticalSnapshot view=ZoneWorld.opticalSnapshot(world);
        return view!=null && view.active() ? view : null;
    }

    private static OpticalCell cell(Object access,BlockPos pos) {
        OpticalSnapshot view=snapshot(access);
        if (view==null) return null;
        int x=pos.getX(), z=pos.getZ();
        return view.cell(x,pos.getY(),z,view.bounds().storageSpace(x>>4,z>>4));
    }

    public static int opacity(Object access,BlockPos pos) {
        OpticalCell cell=cell(access,pos);
        return cell==null ? -1 : cell.opacity();
    }

    public static int emission(int nativeLight,Object provider,BlockPos pos) {
        OpticalCell cell=cell(provider,pos);
        return cell==null ? nativeLight : cell.emission();
    }

    public static VoxelShape face(Object provider,long key,Direction dir) {
        if (key==Long.MAX_VALUE) return null;
        OpticalCell cell=cell(provider,BlockPos.of(key));
        if (cell==null) return null;
        if (!cell.useShapeOcclusion()) return VoxelShapes.empty();
        if (cell.fullOcclusion()) return VoxelShapes.block();
        VoxelShape shape=VoxelShapes.empty();
        for (TerrainCell.Box b:cell.occlusion())
            shape=VoxelShapes.or(shape,VoxelShapes.box(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()));
        return VoxelShapes.getFaceShape(shape,dir);
    }

    public static int lightColor(IBlockDisplayReader view,BlockState state,BlockPos pos) {
        OpticalCell cell=cell(view,pos);
        if (cell==null) return -1;
        if (state.emissiveRendering(view,pos) || cell.emissiveRendering()) return 15728880;
        int block=Math.max(cell.emission(),Math.max(state.getLightValue(view,pos),view.getBrightness(LightType.BLOCK,pos)));
        return view.getBrightness(LightType.SKY,pos)<<20 | block<<4;
    }

    public static int shade(Object access,BlockPos pos) {
        OpticalCell cell=cell(access,pos);
        return cell==null ? -1 : Float.floatToIntBits(cell.shadeBrightness());
    }
    public static int solid(Object access,BlockPos pos) {
        OpticalCell cell=cell(access,pos);
        return cell==null ? -1 : cell.solidRender() ? 1 : 0;
    }
    public static int blocking(Object access,BlockPos pos) {
        OpticalCell cell=cell(access,pos);
        return cell==null ? -1 : cell.viewBlocking() ? 1 : 0;
    }

    static void applyOpticsChanged(LegacyMobTerrain owner,Section key,BitSet changed,OpticalPage before,OpticalPage after) {
        if (key.y()<0 || key.y()>=16) return;
        LegacyBox box=LegacyHooks.box(owner.world);
        if (box==null) return;
        List<Section> meshes=OpticalPage.meshUpdates(key,changed,before,after,owner.view.bounds(),owner.view.special());
        if (meshes!=null) {
            if (meshes.isEmpty()) return;
            Minecraft client=Minecraft.getInstance();
            if (client.getSingleplayerServer()==owner.world.getServer()) client.execute(()->{
                if (client.getSingleplayerServer()!=owner.world.getServer() || !LegacyBindings.inOverworld(client)) return;
                for (Section section:meshes) client.levelRenderer.setSectionDirty(section.x(),section.y(),section.z());
            });
            return;
        }
        OpticalPage a=before==null ? OpticalPage.EMPTY : before, b=after==null ? OpticalPage.EMPTY : after;
        if (a.hasLight() || b.hasLight()) mark(owner.world,key.x(),key.z());
        for (int i=changed.nextSetBit(0);i>=0;i=changed.nextSetBit(i+1))
            if (a.get(i).lightDiffers(b.get(i))) box.lighting.check(key,i);
        Minecraft mc=Minecraft.getInstance();
        if (mc.getSingleplayerServer()==owner.world.getServer()) mc.execute(()->{
            if (mc.getSingleplayerServer()==owner.world.getServer() && LegacyBindings.inOverworld(mc))
                mc.levelRenderer.setSectionDirtyWithNeighbors(key.x(),key.y(),key.z());
        });
    }

    private static void mark(ServerWorld world,int cx,int cz) {
        synchronized (LIT) {
            Set<Long> columns=LIT.computeIfAbsent(world,w -> new HashSet<>());
            for (int dx=-1;dx<=1;dx++) for (int dz=-1;dz<=1;dz++)
                columns.add(net.minecraft.util.math.ChunkPos.asLong(cx+dx,cz+dz));
        }
    }

    static void sanitizeSavedLight(Chunk chunk,net.minecraft.nbt.CompoundNBT tag) {
        if (!(chunk.getLevel() instanceof ServerWorld)) return;
        ServerWorld world=(ServerWorld)chunk.getLevel();
        int cx=chunk.getPos().x,cz=chunk.getPos().z;
        boolean dirty;
        synchronized (LIT) {
            dirty=LIT.getOrDefault(world,Collections.emptySet()).contains(chunk.getPos().toLong());
        }
        if (!dirty) {
            LegacyBox box=LegacyHooks.box(world);
            if (box==null || box.archived() || !box.manifest().bounds().hasForeignLightColumn(box.special(),cx,cz)
                    && box.spaces.column(cx<<4,cz<<4)==null) return;
        }
        net.minecraft.nbt.CompoundNBT level=tag.getCompound("Level");
        level.remove("isLightOn");
        net.minecraft.nbt.ListNBT sections=level.getList("Sections",10);
        for (int i=0;i<sections.size();i++) {
            sections.getCompound(i).remove("BlockLight");
            sections.getCompound(i).remove("SkyLight");
        }
    }

    static void reconcileLoadedChunk(LegacyMobTerrain owner,Chunk chunk) {
        OpticalSnapshot view=snapshot(owner.world);
        LegacyBox box=LegacyHooks.box(owner.world);
        if (view==null || box==null) return;
        int x=chunk.getPos().x,z=chunk.getPos().z;
        for (int dx=-1;dx<=1;dx++) for (int dz=-1;dz<=1;dz++) {
            int cx=x+dx,cz=z+dz;
            OpticalSnapshot.Column column=view.column(cx,cz,view.bounds().storageSpace(cx,cz));
            if (column==null || !column.hasAnyLight()) continue;
            mark(owner.world,cx,cz);
            boolean own=dx==0 && dz==0;
            for (int y=0;y<16;y++) {
                if (!(own ? column.hasLight(y) : column.hasEmitters(y))) continue;
                Section key=new Section(cx,y,cz);
                OpticalPage page=column.page(y);
                for (int i=0;i<4096;i++) if (own ? page.get(i).hasLight() : page.get(i).emission()>0)
                    box.lighting.check(key,i);
            }
        }
    }
}
