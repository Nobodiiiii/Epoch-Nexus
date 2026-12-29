package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Slice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.*;

/** A peer camera in the physical world cannot see a plot's distant storage chunks.
 * Request only public appearance data. The native server keeps all simulation and menus. */
final class PlotModels {
    private static final Direction[] SIDES = Direction.values();
    private record Model(BlockPos at, Long key, String state, int light, int hidden) {}
    private record Page(ChunkPos column, Vec3 center, UUID plot, long revision, List<Model> models) {}
    private record Address(Long key, BlockPos at, ChunkPos column, Vec3 center) {}
    private record Cell(Address address, SableStorage.View view) {}
    private record Cells(Long2ObjectOpenHashMap<Cell> index, Cell[] visible) {
        static final Cells EMPTY = new Cells(new Long2ObjectOpenHashMap<>(), new Cell[0]);
    }
    private record RenderColumn(UUID space,MovingPlots.Pose pose,Vec3 eye) {}
    private record Scene(Object server,String source,List<Page> pages,Cells cells,
                         SpaceCellViews link,long layout,Map<UUID,ChunkPos> grids) {}
    private static volatile Scene scene;
    private ZoneBounds layout;
    private final Map<Section,Page> pages = new LinkedHashMap<>();
    private final Map<TerrainCell.State,String> names = new HashMap<>();
    private final List<Slice> slices = new ArrayList<>();
    private final List<Address> addresses = new ArrayList<>();
    private long layoutRevision = -1;
    private Map<UUID,ChunkPos> grids=Map.of();
    private Cells cells = Cells.EMPTY;
    private int cursor;

    static SableStorage.View view(Level level,BlockPos pos) {
        var snapshot=scene;
        if (snapshot==null || snapshot.cells.index.isEmpty()) return null;
        var cell=snapshot.cells.index.get(pos.asLong());
        if (cell==null) return null;
        var mc=Minecraft.getInstance();
        return mc!=null && mc.level==level && mc.getSingleplayerServer()==snapshot.server && mc.isSameThread()
            && cell.view.space().equals(MovingPlots.id(level,cell.address.column)) ? cell.view : null;
    }

    static void register() {
        var models = new PlotModels();
        NeoForge.EVENT_BUS.addListener(models::tick);
        NeoForge.EVENT_BUS.addListener(models::render);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.server.ServerStoppedEvent e) -> models.clear());
    }

    private void clear() {
        scene = null;
        layout = null;
        pages.clear();
        names.clear();
        slices.clear();
        addresses.clear();
        layoutRevision = -1;
        grids=Map.of();
        cells = Cells.EMPTY;
        cursor = 0;
    }

    // Aligned cells can have no slice. The manifest fixes their addresses, but a
    // sample, body or storage binding can change without any layout revision.
    private void updateCells(ServerLevel level, BlockBoxManifest manifest) {
        if (layoutRevision != manifest.layoutRevision()) {
            addresses.clear();
            var columns=new LinkedHashMap<UUID,ChunkPos>();
            for (var key : manifest.spaces().keySet()) {
                var at = BlockPos.of(key);
                addresses.add(new Address(key, at, new ChunkPos(at), at.getCenter()));
                columns.putIfAbsent(manifest.spaces().get(key),new ChunkPos(at));
            }
            for (var part:manifest.bounds().terrain().parts()) if (part.plotId()!=null)
                columns.putIfAbsent(part.plotId(),new ChunkPos(part.minChunkX,part.minChunkZ));
            grids=Map.copyOf(columns);
            layoutRevision = manifest.layoutRevision();
            cells = Cells.EMPTY;
        }
        Map<Long,Cell> changed = null;
        for (int i=0; i<addresses.size(); i++) {
            var address = addresses.get(i);
            var old = cells.index.get(address.key.longValue());
            var next = SableStorage.view(level, address.at);
            if (Objects.equals(old == null ? null : old.view, next)) continue;
            if (changed == null) changed = new HashMap<>(cells.index);
            if (next == null) changed.remove(address.key);
            else changed.put(address.key, new Cell(address, next));
        }
        if (changed != null) {
            // Publish a new point index, never mutate one used by the render thread.
            var index = Map.copyOf(changed);
            cells = index.isEmpty() ? Cells.EMPTY : new Cells(new Long2ObjectOpenHashMap<>(index),index.values().toArray(Cell[]::new));
        }
    }

    private void tick(ServerTickEvent.Post event) {
        var level = event.getServer().overworld();
        var box = BlockBoxWorldStore.session(level);
        var terrain = ZoneWorld.of(level);
        if (box == null || !box.live() || terrain == null || !terrain.online() || terrain.view == null) {
            if (layout != null) clear();
            return;
        }
        var view = terrain.view;
        if (layout != view.bounds()) {
            clear();
            layout = view.bounds();
            if (MovingPlots.enabled()) for (var slice : layout.spatial().sections()) {
                var key = slice.section;
                if (slice.count(!box.special()) != 0 && MovingPlots.reserved(level, new ChunkPos(key.x(),key.z()))) slices.add(slice);
            }
        }
        updateCells(level, box.manifest());
        var before=scene;
        if (slices.isEmpty() && cells.index.isEmpty() && grids.isEmpty()) {
            scene=null;
            return;
        }
        long deadline = System.nanoTime() + 1_500_000L;
        boolean updated = before==null;
        for (int i=0; i<slices.size(); i++) {
            var slice = slices.get(cursor);
            cursor = (cursor + 1) % slices.size();
            var section = slice.section;
            long revision = view.displayRevision(section);
            var old = pages.get(section);
            if (revision==0) {
                updated |= pages.remove(section)!=null;
            } else if (old == null || old.revision != revision) {
                var column = new ChunkPos(section.x(),section.z());
                var plot = MovingPlots.id(level, column);
                if (plot != null) {
                    var center = new Vec3(section.x()*16+8,section.y()*16+8,section.z()*16+8);
                    pages.put(section, new Page(column, center, plot, revision, collect(slice, view,!box.special())));
                    updated = true;
                } else updated |= pages.remove(section)!=null;
            }
            if (System.nanoTime() >= deadline) break;
        }
        var link=ZoneWorld.spaceViews(level);
        if (updated || before.cells != cells || before.layout!=layoutRevision || before.link!=link) {
            var source=box.special() ? box.manifest().mainInstanceId() : box.manifest().targetInstanceId();
            scene = new Scene(event.getServer(),source,updated ? List.copyOf(pages.values()) : before.pages,cells,
                link,layoutRevision,grids);
        }
    }

    private List<Model> collect(Slice slice, TerrainView view,boolean peer) {
        var result = new ArrayList<Model>();
        var key = slice.section;
        for (int i=slice.next(peer,0); i>=0; i=slice.next(peer,i+1)) {
            int x=key.blockX(i), y=key.blockY(i), z=key.blockZ(i);
            var cell = view.read(x,y,z);
            if (cell == null || !cell.detailed() || cell.has(TerrainCell.AIR)) continue;
            int mask = 0;
            for (var side : SIDES) {
                int nx=x+side.getStepX(), ny=y+side.getStepY(), nz=z+side.getStepZ();
                if (nx>>4 != key.x() || ny>>4 != key.y() || nz>>4 != key.z()) continue;
                var adjacent = view.read(nx,ny,nz);
                if (adjacent != null && adjacent != TerrainCell.UNKNOWN && adjacent.has(TerrainCell.OPAQUE))
                    mask |= 1 << side.get3DDataValue();
            }
            if (mask == 63) continue;
            if (names.size() >= 4096) names.clear();
            String state = names.computeIfAbsent(cell.state(), PlotModels::description);
            var at = new BlockPos(x,y,z);
            result.add(new Model(at,at.asLong(),state,LightTexture.pack(cell.block(),cell.sky()),mask));
        }
        return List.copyOf(result);
    }

    static String description(TerrainCell.State identity) {
        if (identity.name().isEmpty()) return "";
        var tag = new CompoundTag();
        tag.putString("Name",identity.name());
        if (!identity.properties().isEmpty()) {
            var properties = new CompoundTag();
            identity.properties().forEach(properties::putString);
            tag.put("Properties",properties);
        }
        return tag.toString();
    }

    private void render(RenderLevelStageEvent event) {
        var current = scene;
        if (current == null || event.getStage() != RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) return;
        var client = Minecraft.getInstance();
        var level = client.level;
        if (level == null || client.getSingleplayerServer() != current.server) return;
        if (current.link!=null && !current.grids.isEmpty()) {
            var transforms=new HashMap<UUID,SpaceCellViews.Poses>();
            current.grids.forEach((id,column)->{
                var pair=SablePlots.clientPoses(level,column,id);
                if (pair!=null) transforms.put(id,pair);
            });
            current.link.publishPoses(current.layout,transforms);
        }
        var camera = event.getCamera().getPosition();
        var stack = event.getPoseStack();
        var buffers = client.renderBuffers().bufferSource();
        // Keep draw order. A storage column has one pose for this render event,
        // but its occupant and interpolated pose can both change by the next event.
        var poses=current.cells.visible.length==0 ? null : new HashMap<ChunkPos,RenderColumn>();
        for (var cell : current.cells.visible) {
            var at=cell.address.at;
            var view=cell.view;
            var column=cell.address.column;
            var frame=poses.get(column);
            if (frame==null || !frame.space.equals(view.space())) {
                var transform=SablePlots.renderPose(level,column,view.space());
                frame=new RenderColumn(view.space(),transform,transform==null ? null : transform.local(camera));
                poses.put(column,frame);
            }
            var pose=frame.pose;
            if (pose==null) continue;
            var center=pose.global(cell.address.center);
            if (!event.getFrustum().isVisible(AABB.ofSize(center,3,3,3))) continue;
            var eye=frame.eye;
            var sample=view.sample();
            stack.pushPose();
            try {
                pose.rotate(stack);
                stack.translate(at.getX()-eye.x,at.getY()-eye.y,at.getZ()-eye.z);
                var physical=BlockPos.containing(center);
                int light=LightTexture.pack(Math.max(sample.light(),level.getBrightness(LightLayer.BLOCK,physical)),
                    level.getBrightness(LightLayer.SKY,physical));
                if (AppearanceClient.draw(current.source,sample.model(),stack,buffers,light,0,true))
                    com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_MODEL_DRAW.hit();
                else com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_MODEL_PENDING.hit();
            } finally { stack.popPose(); }
        }
        if (!ZoneLocalSession.ownsNativePlayer()) return;
        for (var page : current.pages) {
            if (page.models.isEmpty()) continue;
            var pose = SablePlots.renderPose(level,page.column,page.plot);
            if (pose == null) continue;
            var center = pose.global(page.center);
            if (!event.getFrustum().isVisible(AABB.ofSize(center,32,32,32))) continue;
            // Subtract the inverse camera before float conversion, including at 20M+ block addresses.
            var eye = pose.local(camera);
            stack.pushPose();
            try {
                pose.rotate(stack);
                for (var model : page.models) {
                    var at = model.at;
                    if (current.cells.index.containsKey(model.key)) continue;
                    var proxy = level.getBlockState(at);
                    if (!(proxy.getBlock() instanceof ZoneProxyBlock) || proxy.getValue(ZoneProxyBlock.DORMANT)
                            || proxy.getValue(ZoneProxyBlock.SHAPE) == ZoneProxyBlock.Shape.EMPTY) continue;
                    stack.pushPose();
                    try {
                        stack.translate(at.getX()-eye.x,at.getY()-eye.y,at.getZ()-eye.z);
                        var physical = BlockPos.containing(pose.global(Vec3.atCenterOf(at)));
                        int blockLight = Math.max(proxy.getLightEmission(level, at),
                            level.getBrightness(LightLayer.BLOCK, physical));
                        int skyLight = level.getBrightness(LightLayer.SKY, physical);
                        int light = net.minecraft.client.renderer.LightTexture.pack(blockLight, skyLight);
                        AppearanceClient.draw(current.source,model.state,stack,buffers,light,model.hidden,false);
                    } finally { stack.popPose(); }
                }
            } finally { stack.popPose(); }
        }
    }
}
