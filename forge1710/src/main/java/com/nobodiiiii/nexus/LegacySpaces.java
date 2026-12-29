package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BlockCall.Move;
import com.nobodiiiii.nexus.box.BlockCall.Reply;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.WorldServer;

import java.io.IOException;
import java.util.*;

import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;

/** Native storage and public geometry for a grid whose pose is owned by the peer. */
final class LegacySpaces extends SpaceTransfer<Long,Integer,TileEntity,NBTTagCompound> {
    private static final int[][] SIDES={{0,-1,0},{0,1,0},{0,0,-1},{0,0,1},{-1,0,0},{1,0,0}};
    private final LegacyBox box;
    private final WorldServer world;
    private final Set<Long> dirty=new LinkedHashSet<>();
    private Map<ChunkKey,UUID> bindings=Collections.emptyMap();
    private volatile Map<ChunkKey,UUID> columns=Collections.emptyMap();
    private volatile SpaceCellViews channel;
    final LegacySpaceClient client;
    private static final class Material {
        final UUID space;
        final int state;
        Material(UUID space,int state) { this.space=space; this.state=state; }
    }
    private final Map<Long,Material> materials=new java.util.concurrent.ConcurrentHashMap<>();

    // Keep the shape hint until the native client chunk arrives.
    Integer clientState(int x,int y,int z) {
        if (materials.isEmpty()) return null;
        long at=ZoneCells.pack(x,y,z);
        Material material=materials.get(at);
        return material!=null && material.space.equals(box.manifest().spaces().get(at)) && box.owns(at)
            ? material.state : null;
    }

    LegacySpaces(LegacyBox box) {
        super(box,box.projection);
        this.box=box;
        world=box.world;
        client=new LegacySpaceClient(box);
    }

    void refresh() throws IOException {
        BlockBoxManifest manifest=box.manifest();
        Map<ChunkKey,UUID> next=manifest.spaces().isEmpty() && manifest.bounds().cells().isEmpty()
            ? Collections.emptyMap() : SpaceColumns.read(manifest,box.mainWorld());
        if (bindings.equals(next)) return;
        bindings=next;
        box.updateTickets();
        if (box.resources()!=null) box.resources().bindingsChanged();
        dirty.addAll(manifest.spaces().keySet());
    }

    Set<ChunkKey> ticking() {
        BlockBoxManifest manifest=box.manifest();
        columns=SpaceColumns.cells(manifest,bindings::get);
        Set<ChunkKey> required=new LinkedHashSet<>(manifest.bounds().columns());
        required.addAll(columns.keySet());
        return required;
    }

    Map<ChunkKey,UUID> columns() { return columns; }

    UUID column(int x,int z) {
        return SpaceColumns.at(columns,x,z);
    }

    void layout(BlockBoxManifest previous) {
        if (box.archived()) client.close();
        materials.keySet().retainAll(box.manifest().spaces().keySet());
        box.manifest().spaces().forEach((pos,id)->{
            if (!id.equals(previous.spaces().get(pos))) dirty.add(pos);
        });
    }

    void dirty(int x,int y,int z) {
        if (box.manifest().spaces().isEmpty()) return;
        if (!materials.isEmpty() && LegacyTerrainAccess.valid(x,y,z)) materials.remove(ZoneCells.pack(x,y,z));
        mark(x,y,z);
        for (int[] side:SIDES) mark(x+side[0],y+side[1],z+side[2]);
    }
    private void mark(int x,int y,int z) {
        if (!LegacyTerrainAccess.valid(x,y,z)) return;
        long at=ZoneCells.pack(x,y,z);
        if (box.manifest().spaces().containsKey(at)) dirty.add(at);
    }

    void publish() throws IOException {
        if (!box.live()) return;
        SpaceCellViews link=ZoneWorld.spaceViews(world);
        if (link==null) return;
        BlockBoxManifest manifest=box.manifest();
        if (channel!=link) {
            channel=link;
            dirty.addAll(manifest.spaces().keySet());
        }
        client.publish(manifest);
        if (dirty.isEmpty() && manifest.spaces().isEmpty()) return;
        link.drain(manifest.layoutRevision(),change->{
            if (change.invalidated() && change.space().equals(manifest.spaces().get(change.position()))
                    && box.owns(change.position())) dirty.add(change.position());
        });
        link.publishDirty(dirty,box::manifest,box::loaded,(key,space) -> {
            if (!box.owns(key)) return null;
            ZoneWorld scope=ZoneWorld.beginBlockCallback(world);
            Reply sample;
            try { sample=view(key,state(key),0); }
            finally { if (scope!=null) scope.endBlockCallback(); }
            return new SpaceCellViews.Update(manifest.layoutRevision(),key,space,sample);
        });
    }

    SpaceCellViews.Pose pose(UUID id,boolean render) {
        SpaceCellViews link=channel;
        if (link==null || id==null) return null;
        long layout=box.manifest().layoutRevision();
        return render ? link.pose(layout,id) : link.logicalPose(layout,id);
    }

    @Override protected Long position(long key) { return key; }
    @Override protected long key(Long pos) { return pos; }
    @Override protected boolean available(Long pos) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        if (!LegacyTerrainAccess.valid(x,y,z)) return false;
        return box.live() && !box.saving() && !box.cells.waitingForReceipt() && !box.placing()
            && !box.holdsResources(pos) && !world.captureBlockSnapshots && !world.restoringBlockSnapshots;
    }
    @Override protected boolean loaded(Long pos) {
        return LegacyTerrainAccess.valid(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos)) && box.loaded(pos);
    }
    @Override protected boolean permits(Long pos) {
        return box.permits(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected Integer state(Long pos) {
        return LegacyBlocks.stored(world,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected boolean air(Integer state) { return LegacyBlockAccess.blockOf(state)==LegacyBlocks.AIR; }
    @Override protected boolean proxy(Integer state) { return LegacyBlockAccess.blockOf(state)==LegacyContent.PROXY; }
    @Override protected boolean hasTile(Integer state) {
        return LegacyBlockAccess.blockOf(state).hasTileEntity(LegacyBlockAccess.metaOf(state));
    }
    @Override protected TileEntity tile(Long pos) {
        return world.getTileEntity(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected Reason blocked(Long to,Move move,Integer prior) {
        int x=ZoneCells.x(to),y=ZoneCells.y(to),z=ZoneCells.z(to);
        if (hasTile(prior) || world.getChunkFromChunkCoords(x>>4,z>>4).chunkTileEntityMap.containsKey(new ChunkPosition(x&15,y,z&15)))
            return Reason.target_be;
        if (air(prior)) return null;
        if (move.targetSpace()!=null || proxy(prior) || !LegacyBlockAccess.blockOf(prior).isReplaceable(world,x,y,z))
            return Reason.target_occupied;
        return box.owns(to) && permits(to) ? null : Reason.owner_mismatch;
    }
    @Override protected Integer rotate(Integer state,int rotation) {
        int steps=rotation&3;
        if (steps==0 || air(state) || proxy(state)) return state;
        try {
            LegacyPalette.State parsed=LegacyPalette.raw(state);
            Map<String,String> props=parsed.properties();
            if (props.isEmpty()) return state;
            Map<String,String> next=new TreeMap<>(props);
            boolean changed=false;
            String facing=props.get("facing");
            if (facing!=null) {
                String rotated=rotateDirection(facing,steps);
                if (!rotated.equals(facing)) { next.put("facing",rotated); changed=true; }
            }
            String axis=props.get("axis");
            if (axis!=null && (steps&1)!=0) {
                if ("x".equals(axis)) { next.put("axis","z"); changed=true; }
                else if ("z".equals(axis)) { next.put("axis","x"); changed=true; }
            }
            String rot=props.get("rotation");
            if (rot!=null) {
                int value=Integer.parseInt(rot);
                next.put("rotation",Integer.toString((value+steps*4)&15));
                changed=true;
            }
            if (props.containsKey("north") && props.containsKey("east")
                    && props.containsKey("south") && props.containsKey("west")) {
                String[] dirs={"north","east","south","west"};
                for (int i=0;i<4;i++) next.put(dirs[(i+steps)&3],props.get(dirs[i]));
                changed=true;
            }
            if (!changed) return state;
            int id=state>>>4;
            return LegacyPalette.project(new LegacyPalette.State(parsed.name(),next),code->(code>>>4)==id);
        } catch (IOException | NumberFormatException ignored) {
            return state;
        }
    }
    private static String rotateDirection(String dir,int steps) {
        String[] ring={"north","east","south","west"};
        for (int i=0;i<4;i++) if (ring[i].equals(dir)) return ring[(i+steps)&3];
        return dir;
    }
    @Override protected NBTTagCompound save(TileEntity tile) {
        NBTTagCompound data=new NBTTagCompound();
        tile.writeToNBT(data);
        return data;
    }
    @Override protected void put(Long pos,Integer target,NBTTagCompound data) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        world.getChunkFromChunkCoords(x>>4,z>>4).func_150807_a(x&15,y,z&15,
            LegacyBlockAccess.blockOf(target),LegacyBlockAccess.metaOf(target));
        if (!state(pos).equals(target)) throw new IllegalStateException("Failed to place native material at "+x+","+y+","+z);
        if (data!=null) restore(pos,data);
    }
    @Override protected void restore(Long pos,NBTTagCompound data) {
        TileEntity tile=tile(pos);
        if (tile==null) throw new IllegalStateException("No native tile at "+ZoneCells.x(pos)+","+ZoneCells.y(pos)+","+ZoneCells.z(pos));
        data.setInteger("x",ZoneCells.x(pos));
        data.setInteger("y",ZoneCells.y(pos));
        data.setInteger("z",ZoneCells.z(pos));
        tile.readFromNBT(data);
        tile.markDirty();
    }
    @Override protected void clear(Long pos) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        if (hasTile(state(pos))) world.removeTileEntity(x,y,z);
        world.getChunkFromChunkCoords(x>>4,z>>4).func_150807_a(x&15,y,z&15,LegacyBlocks.AIR,0);
        if (!air(state(pos))) throw new IllegalStateException("Failed to clear native material at "+x+","+y+","+z);
    }
    @Override protected void changed(Long pos) { box.changed(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos)); }
    @Override protected void sendRemoval(Long pos,Integer original) {
        world.markBlockForUpdate(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected void notifyPlacement(Long pos,Integer state) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        if (LegacyBlocks.stored(world,x,y,z)==state) {
            world.markBlockForUpdate(x,y,z);
            world.notifyBlockChange(x,y,z,LegacyBlocks.AIR);
        }
    }
    @Override protected boolean releaseMoved(ZoneCells release) throws IOException { return box.cells.releaseMoved(release); }
    @Override protected int flags(Long pos,Integer state) { return box.blocks.flags(pos,state); }
    @Override protected void refused(String message) {
        Count.SPACE_MOVE_REFUSED.hit();
        box.owner.runtime.bridge().diagnostics.put("spaceMoveRefused",message);
    }

    @Override protected Reply view(Long pos,Integer state,int result) {
        UUID space=box.manifest().spaces().get(pos);
        if (space==null || !box.owns(pos)) return Reply.DENIED;
        if (air(state)) {
            materials.remove(pos);
            return new Reply(ANONYMOUS,result,0);
        }
        if (proxy(state)) return Reply.DENIED;
        materials.put(pos,new Material(space,state));
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        Block block=LegacyBlockAccess.blockOf(state);
        int meta=LegacyBlockAccess.metaOf(state);
        List<AxisAlignedBB> boxes=new ArrayList<>();
        block.addCollisionBoxesToList(world,x,y,z,AxisAlignedBB.getBoundingBox(x-4,y-4,z-4,x+5,y+5,z+5),boxes,null);
        if (boxes.size()>TerrainCell.MAX_BOXES) {
            AxisAlignedBB bounds=boxes.get(0);
            for (int i=1;i<boxes.size();i++) bounds=bounds.func_111270_a(boxes.get(i));
            boxes=Collections.singletonList(bounds);
        }
        List<TerrainCell.Box> collisions=new ArrayList<>(boxes.size());
        for (AxisAlignedBB a:boxes)
            collisions.add(TerrainCell.Box.of(a.minX-x,a.minY-y,a.minZ-z,a.maxX-x,a.maxY-y,a.maxZ-z));
        block.setBlockBoundsBasedOnState(world,x,y,z);
        List<TerrainCell.Box> selection=Collections.singletonList(TerrainCell.Box.of(
            block.getBlockBoundsMinX(),block.getBlockBoundsMinY(),block.getBlockBoundsMinZ(),
            block.getBlockBoundsMaxX(),block.getBlockBoundsMaxY(),block.getBlockBoundsMaxZ()));
        String model=LegacyAppearance.describe(block,meta);
        Appearance.request(Collections.singletonList(model));
        int flags=flags(pos,state)&511;
        BlockCall.SpaceView sample=new BlockCall.SpaceView(model,collisions,selection,ProxyBlockFlags.unpack(flags).lightLevel());
        return new Reply(BlockCall.Status.VALUE,box.blocks.describe(state),result,flags,sample);
    }
}
