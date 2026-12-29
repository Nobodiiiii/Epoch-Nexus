package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BlockCall.Move;
import com.nobodiiiii.nexus.box.BlockCall.Reply;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.Direction;
import net.minecraft.util.Rotation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.server.ServerWorld;

import java.io.IOException;
import java.util.*;

import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;

/** Native storage and public geometry for a grid whose pose is owned by the peer. */
final class LegacySpaces extends SpaceTransfer<BlockPos,BlockState,TileEntity,CompoundNBT> {
    private final LegacyBox box;
    private final ServerWorld world;
    private final Set<Long> dirty=new LinkedHashSet<>();
    private Map<ChunkKey,UUID> bindings=Collections.emptyMap();
    private volatile SpaceColumns columns=SpaceColumns.EMPTY;
    private SpaceCellViews channel;
    private static final class Material {
        final UUID space;
        final BlockState state;
        Material(UUID space,BlockState state) { this.space=space; this.state=state; }
    }
    private final Map<Long,Material> materials=new java.util.concurrent.ConcurrentHashMap<>();

    // The player watches the physical camera, not the grid's distant storage chunk.
    BlockState clientState(int x,int y,int z) {
        if (materials.isEmpty() || columns.column(x>>4,z>>4)==null) return null;
        long at=ZoneCells.pack(x,y,z);
        Material material=materials.get(at);
        return material!=null && material.space.equals(box.manifest().spaces().get(at)) && box.owns(at)
            ? material.state : null;
    }

    LegacySpaces(LegacyBox box) {
        super(box,box.projection);
        this.box=box;
        world=box.world;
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
        return columns.column(x>>4,z>>4);
    }

    void layout(BlockBoxManifest previous) {
        materials.keySet().retainAll(box.manifest().spaces().keySet());
        box.manifest().spaces().forEach((pos,id)->{
            if (!id.equals(previous.spaces().get(pos))) dirty.add(pos);
        });
    }

    void dirty(int x,int y,int z) {
        if (box.manifest().spaces().isEmpty()) return;
        BlockPos pos=new BlockPos(x,y,z);
        if (!materials.isEmpty() && LegacyTerrainAccess.valid(pos)) materials.remove(key(pos));
        mark(pos);
        for (Direction side:Direction.values()) mark(pos.relative(side));
    }
    private void mark(BlockPos pos) {
        if (!LegacyTerrainAccess.valid(pos)) return;
        long at=key(pos);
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
        if (dirty.isEmpty() && manifest.spaces().isEmpty()) return;
        link.drain(manifest.layoutRevision(),change->{
            if (change.invalidated() && change.space().equals(manifest.spaces().get(change.position()))
                    && box.owns(change.position())) dirty.add(change.position());
        });
        link.publishDirty(dirty,box::manifest,box::loaded,(key,space) -> {
            if (!box.owns(key)) return null;
            BlockPos pos=position(key);
            ZoneWorld scope=ZoneWorld.beginBlockCallback(world);
            Reply sample;
            try { sample=view(pos,LegacyBlocks.stored(world,pos),0); }
            finally { if (scope!=null) scope.endBlockCallback(); }
            return new SpaceCellViews.Update(manifest.layoutRevision(),key,space,sample);
        });
    }

    @Override protected BlockPos position(long key) { return LegacyBlockAccess.position(key); }
    @Override protected long key(BlockPos pos) { return LegacyBlockAccess.address(pos); }
    @Override protected boolean available(BlockPos pos) {
        if (!LegacyTerrainAccess.valid(pos) || !world.getWorldBorder().isWithinBounds(pos)) return false;
        long at=key(pos);
        return box.live() && !box.saving() && !box.cells.waitingForReceipt() && !box.placing()
            && !box.holdsResources(at) && !world.captureBlockSnapshots && !world.restoringBlockSnapshots;
    }
    @Override protected boolean loaded(BlockPos pos) { return LegacyTerrainAccess.valid(pos) && box.loaded(key(pos)); }
    @Override protected boolean permits(BlockPos pos) { return box.permits(pos.getX(),pos.getY(),pos.getZ()); }
    @Override protected BlockState state(BlockPos pos) { return world.getBlockState(pos); }
    @Override protected boolean air(BlockState state) { return state.getBlock()==LegacyBlocks.AIR; }
    @Override protected boolean proxy(BlockState state) { return state.getBlock()==LegacyContent.PROXY; }
    @Override protected boolean hasTile(BlockState state) { return state.hasTileEntity(); }
    @Override protected TileEntity tile(BlockPos pos) { return world.getBlockEntity(pos); }
    @Override protected Reason blocked(BlockPos to,Move move,BlockState prior) {
        if (hasTile(prior) || world.getChunkAt(to).getBlockEntities().containsKey(to)) return Reason.target_be;
        if (air(prior)) return null;
        if (move.targetSpace()!=null || proxy(prior) || !prior.getMaterial().isReplaceable()) return Reason.target_occupied;
        return box.owns(key(to)) && permits(to) ? null : Reason.owner_mismatch;
    }
    @Override protected BlockState rotate(BlockState state,int rotation) { return state.rotate(Rotation.values()[rotation]); }
    @Override protected CompoundNBT save(TileEntity tile) { return tile.save(new CompoundNBT()); }
    @Override protected void put(BlockPos pos,BlockState target,CompoundNBT data) {
        world.getChunkAt(pos).setBlockState(pos,target,false);
        if (state(pos)!=target) throw new IllegalStateException("Failed to place native material at "+pos);
        if (data!=null) restore(pos,data);
    }
    @Override protected void restore(BlockPos pos,CompoundNBT data) {
        TileEntity tile=tile(pos);
        if (tile==null) throw new IllegalStateException("No native tile at "+pos);
        data.putInt("x",pos.getX());
        data.putInt("y",pos.getY());
        data.putInt("z",pos.getZ());
        tile.load(state(pos),data);
        tile.setChanged();
    }
    @Override protected void clear(BlockPos pos) {
        if (hasTile(state(pos))) world.removeBlockEntity(pos);
        world.getChunkAt(pos).setBlockState(pos,LegacyBlocks.AIR.defaultBlockState(),false);
        if (!air(state(pos))) throw new IllegalStateException("Failed to clear native material at "+pos);
    }
    @Override protected void changed(BlockPos pos) { box.changed(pos.getX(),pos.getY(),pos.getZ()); }
    @Override protected void sendRemoval(BlockPos pos,BlockState original) {
        world.sendBlockUpdated(pos,original,LegacyBlocks.AIR.defaultBlockState(),3);
    }
    @Override protected void notifyPlacement(BlockPos pos,BlockState state) {
        if (LegacyBlocks.stored(world,pos)==state)
            world.markAndNotifyBlock(pos,world.getChunkAt(pos),LegacyBlocks.AIR.defaultBlockState(),state,3,512);
    }
    @Override protected boolean releaseMoved(ZoneCells release) throws IOException { return box.cells.releaseMoved(release); }
    @Override protected int flags(BlockPos pos,BlockState state) { return box.blocks.flags(pos,state); }
    @Override protected void refused(String message) {
        Count.SPACE_MOVE_REFUSED.hit();
        box.owner.runtime.bridge().diagnostics.put("spaceMoveRefused",message);
    }

    @Override protected Reply view(BlockPos pos,BlockState state,int result) {
        long at=key(pos);
        UUID space=box.manifest().spaces().get(at);
        if (space==null || !box.owns(at)) return Reply.DENIED;
        if (air(state)) {
            materials.remove(at);
            return new Reply(ANONYMOUS,result,0);
        }
        if (proxy(state)) return Reply.DENIED;
        materials.put(at,new Material(space,state));
        List<TerrainCell.Box> collisions=boxes(state.getCollisionShape(world,pos));
        List<TerrainCell.Box> selection=boxes(state.getShape(world,pos));
        String model=NBTUtil.writeBlockState(state).toString();
        Appearance.request(Collections.singletonList(model));
        int flags=flags(pos,state)&511;
        BlockCall.SpaceView sample=new BlockCall.SpaceView(model,collisions,selection,ProxyBlockFlags.unpack(flags).lightLevel());
        return new Reply(BlockCall.Status.VALUE,box.blocks.describe(state),result,flags,sample);
    }

    private static List<TerrainCell.Box> boxes(net.minecraft.util.math.shapes.VoxelShape shape) {
        List<AxisAlignedBB> parts=shape.toAabbs();
        if (parts.size()>TerrainCell.MAX_BOXES) parts=Collections.singletonList(shape.bounds());
        List<TerrainCell.Box> result=new ArrayList<>(parts.size());
        for (AxisAlignedBB a:parts)
            result.add(TerrainCell.Box.of(a.minX,a.minY,a.minZ,a.maxX,a.maxY,a.maxZ));
        return result;
    }
}
