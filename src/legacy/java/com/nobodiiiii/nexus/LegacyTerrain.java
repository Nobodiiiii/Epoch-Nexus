package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockOperation;
import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.box.BoxBiomes;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.box.TerrainPages;
import com.nobodiiiii.nexus.box.MigrationGrid;
import com.nobodiiiii.nexus.box.TerrainMapping;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.bridge.BlockContext;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import net.minecraft.block.Block;
import net.minecraft.nbt.*;
import net.minecraft.world.WorldServer;
import net.minecraft.tileentity.TileEntity;

import java.io.*;
import java.util.*;

/** The same paged, compressed region format used by modern native worlds. Validate all pages before any write. */
final class LegacyTerrain implements BlockContext.Lookup {
    private final LegacyBox box;
    private final WorldServer world;
    private final Map<Integer,String> states = new HashMap<>();
    private final MigrationGrid.Positions<Long> cells;
    private final ZoneBounds bounds;
    private final BoxMigration.Exclusions exclusions;
    private TerrainMapping<Integer> mapping;
    private MigrationRules.Environment environment() {
        return LegacyStates.environment(box.owner.runtime.loader());
    }
    private List<BiomeGrid> biomes;
    private byte[] requiredRemainder;

    LegacyTerrain(LegacyBox box) throws IOException {
        this.box = box;
        this.world = box.world;
        this.bounds = box.manifest().transferBounds();
        exclusions = new BoxMigration.Exclusions(box.manifest());
        this.cells = BoxMigration.volume(box).positions(ZoneCells::pack);
        if (cells.isEmpty() || !bounds.fitsHeight(0, 256, box.special())) throw new BoxMigration.Declined("旧版时区须位于 Y = 0 至 255");
        for (ChunkKey key : bounds.columns())
            if (!LegacyBlocks.loaded(world, key.x, key.z)) throw new BoxMigration.Pending("原生区块仍在加载 " + key);
    }

    @Override public String state(int x, int y, int z) throws IOException {
        if (y < 0 || y >= 256) return LegacyStates.raw(0).text();
        if (!LegacyBlocks.loaded(world, x >> 4, z >> 4)) return null;
        Block block = LegacyBlocks.block(world, x, y, z);
        if (!LegacyBlocks.name(block).startsWith("minecraft:")) return null;
        int id = LegacyStates.code(block, LegacyBlocks.meta(world, x, y, z));
        String state = states.get(id);
        if (state == null) states.put(id, state = LegacyStates.raw(id).text());
        return state;
    }

    @Override public boolean solid(int x, int y, int z) throws IOException {
        if (!LegacyBlocks.loaded(world, x >> 4, z >> 4)) throw BlockContext.unavailable();
        return y >= 0 && y < 256 && LegacyBlocks.opaque(world, x, y, z);
    }

    private LegacyPalette.State capture(int x, int y, int z,TerrainMapping.Source source,ZoneCells pending) throws IOException {
        Block block = LegacyBlocks.block(world, x, y, z);
        String name = LegacyBlocks.name(block);
        int meta = LegacyBlocks.meta(world, x, y, z);
        if (block == LegacyContent.PROXY) {
            if (bounds.takesMaterials()) throw BlockOperation.conflict(ZoneCells.pack(x,y,z),"所属端仍有异侧占位方块");
            throw new BoxMigration.Declined("迁移范围内仍有异侧占位方块 (" + x + ", " + y + ", " + z + ")");
        }
        boolean reserveAir = BlockOperation.reservesOnlyAir(box.manifest());
        if ((!reserveAir || block == LegacyBlocks.AIR) && !pending.contains(ZoneCells.pack(x,y,z)) && source.accepts(name) && !LegacyBlocks.hasEntity(block, meta) && LegacyBlocks.tile(world, x, y, z) == null) {
            try {
                LegacyPalette.State state = LegacyStates.transfer(block,meta,x,y,z,this);
                if (!bounds.takesMaterials()) return state;
                int code = LegacyStates.code(block,meta);
                Integer restored = LegacyStates.REGISTRY.construct(new MigrationRules.State(state.name(),state.properties()));
                if (restored != null && restored == code && LegacyBlocks.material(world,x,y,z,code)) return state;
            } catch (IOException unresolved) { /* keep the original native state */ }
        }
        exclusions.preserve(ZoneCells.pack(x, y, z), name);
        return LegacyStates.raw(0);
    }

    private static NBTTagCompound encode(LegacyPalette.State state) {
        NBTTagCompound out = new NBTTagCompound();
        out.setString("Name", state.name());
        if (state.metadata() >= 0) {
            out.setString("NativeName",state.nativeName());
            out.setInteger("Meta",state.metadata());
        }
        if (!state.properties().isEmpty()) {
            NBTTagCompound properties = new NBTTagCompound();
            state.properties().forEach(properties::setString);
            out.setTag("Properties", properties);
        }
        return out;
    }

    private static Integer decode(NBTTagCompound entry,TerrainMapping<Integer> mapping,int count) throws IOException {
        String name = entry.getString("Name");
        Map<String,String> properties = new TreeMap<>();
        NBTTagCompound props = entry.getCompoundTag("Properties");
        for (String key : LegacyBlocks.keys(props)) {
            if (!props.hasKey(key,8)) throw new IOException("迁移属性必须为字符串");
            properties.put(key,props.getString(key));
        }
        String nativeName = entry.getString("NativeName");
        int meta = entry.hasKey("Meta") ? entry.getInteger("Meta") : -1;
        if (mapping != null) return mapping.resolve(name,properties,nativeName,meta,count);
        if (meta < 0 && name.startsWith("minecraft:")) return LegacyStates.decode(new LegacyPalette.State(name,properties));
        Integer state = LegacyStates.REGISTRY.construct(new MigrationRules.State(meta >= 0 ? nativeName : name,
            meta >= 0 ? Collections.emptyMap() : properties,meta));
        if (state == null) throw new IOException("原端无法回读迁移状态 " + name);
        return state;
    }

    byte[] capture() throws IOException {
        boolean returning = BoxMigration.migration(box);
        if (returning != box.special()) throw new IOException("原生区块源端不符");
        // The source also checks physical proxy custody before a creation
        // permit. Seeding after the permit is too late to decline an edit.
        box.requireEmptyProxies();
        if (bounds.takesMaterials()) LegacyBlocks.checkEvents(world, box.manifest());
        // Only the source would lose ownership of its queued work. The
        // destination's WorldServer checks the resident block when due.
        ZoneCells.Builder queued = new ZoneCells.Builder();
        ZoneSpatialIndex area = bounds.spatial(0,256);
        for (ChunkKey key : bounds.columns()) LegacyBlocks.pending(world,key.x,key.z,area,queued);
        ZoneCells pending = queued.build();
        TerrainMapping.Source source = TerrainMapping.source(box.mainWorld(),environment(),box.otherVersion());
        NBTTagCompound region = new NBTTagCompound();
        region.setByteArray("mapping",source.header());
        BlockBoxManifest manifest = box.manifest();
        region.setString("zone", manifest.zoneId().toString());
        region.setLong("scope", manifest.scopeEpoch());
        region.setLong("geometry", manifest.geometryRevision());
        region.setBoolean("returning", returning);
        region.setByteArray("biomes", BoxBiomes.capture(box));
        TerrainPages.Writer<LegacyPalette.State> writer = writer(region, cells.grid());
        for (long p : cells) {
            int x = ZoneCells.x(p), y = ZoneCells.y(p), z = ZoneCells.z(p);
            LegacyPalette.State state = exclusions.skips(p) ? LegacyStates.raw(0) : capture(x,y,z,source,pending);
            writer.add(state, returning || exclusions.skips(p) ? 0 : box.read(true, x, y, z));
        }
        writer.finish();
        region.setByteArray("retained",exclusions.bytes());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(region, output);
        return output.toByteArray();
    }

    static TerrainPages.Writer<LegacyPalette.State> writer(NBTTagCompound region, MigrationGrid grid) {
        NBTTagList pages = new NBTTagList();
        region.setInteger("format", TerrainPages.FORMAT);
        region.setTag("pages", pages);
        return new TerrainPages.Writer<>(grid, (address, states, words) -> {
            NBTTagCompound page = new NBTTagCompound();
            page.setLong("section",address.address());
            page.setByteArray("mask",address.selection());
            NBTTagList palette = new NBTTagList();
            for (LegacyPalette.State state : states) palette.appendTag(encode(state));
            page.setIntArray("data", words);
            page.setTag("palette", palette);
            pages.appendTag(page);
        });
    }

    static TerrainPages<Integer> decodePages(NBTTagCompound region, MigrationGrid grid, boolean retainMissing) throws IOException {
        return decodePages(region,grid,retainMissing,null,i -> false);
    }

    static TerrainPages<Integer> decodePages(NBTTagCompound region, MigrationGrid grid,boolean retainMissing,
            TerrainMapping<Integer> mapping,java.util.function.IntPredicate skipped) throws IOException {
        NBTTagList pages = region.getTagList("pages", 10);
        if (region.hasKey("cells") || !region.hasKey("format", 3)) throw new IOException("原生搬迁暂存格式不符");
        return TerrainPages.read(grid, region.getInteger("format"), pages.tagCount(), (n, address) -> {
            NBTTagCompound page = pages.getCompoundTagAt(n);
            if (!page.hasKey("section",4) || !page.hasKey("mask",7))
                throw new IOException("迁移页缺少区段坐标或选区位图");
            address.verify(page.getLong("section"),page.getByteArray("mask"));
            if (page.hasKey("tiles")) throw new IOException("请将方块实体留在所属版本的原生时区");
            NBTTagList palette = page.getTagList("palette", 10);
            int[] words = page.getIntArray("data");
            int[] frequency = mapping == null ? null : mapping.frequencies(address,words,palette.tagCount(),skipped);
            return new TerrainPages.Input<>(words, palette.tagCount(), id -> {
                NBTTagCompound entry = palette.getCompoundTagAt(id);
                if (!entry.hasKey("Name",8) || entry.hasKey("Meta") != entry.hasKey("NativeName")
                        || entry.hasKey("Meta") && (!entry.hasKey("Meta",3) || !entry.hasKey("NativeName",8))
                        || entry.hasKey("Properties") && !entry.hasKey("Properties", 10))
                    throw new IOException("迁移状态名称或属性无效");
                if (mapping != null) return decode(entry,mapping,frequency[id]);
                try { return decode(entry,null,0); }
                catch (IOException | IllegalArgumentException unsupported) {
                    if (!retainMissing) throw unsupported;
                    return null;
                }
            });
        });
    }

    private TerrainPages<Integer> read(byte[] data) throws IOException {
        NBTTagCompound region = CompressedStreamTools.readCompressed(new ByteArrayInputStream(data));
        BlockBoxManifest m = box.manifest();
        if (!region.getString("zone").equals(m.zoneId().toString()) || region.getLong("scope") != m.scopeEpoch()
                || region.getLong("geometry") != m.geometryRevision() || !region.hasKey("returning", 1)
                || region.getBoolean("returning") != BoxMigration.migration(box))
            throw new IOException("原生迁移版本或写权已变化");
        if (!region.hasKey("biomes", 7)) throw new IOException("迁移缺少群系数据");
        biomes = BoxBiomes.decode(bounds, BoxMigration.migration(box), region.getByteArray("biomes"));
        if (!region.hasKey("retained",7)) throw new IOException("原生搬迁缺少保留页");
        exclusions.read(region.getByteArray("retained"));
        requiredRemainder = region.hasKey("requiredRemainder",7) ? region.getByteArray("requiredRemainder") : null;
        boolean receiver = box.special() != BoxMigration.migration(box);
        if (!region.hasKey("mapping",7)) throw new IOException("原生搬迁缺少规则信息");
        byte[] header = region.getByteArray("mapping");
        if (receiver) mapping = TerrainMapping.receiver(box.mainWorld(),header,box.otherVersion(),environment(),LegacyStates.REGISTRY).forArea(bounds);
        else TerrainMapping.verifySource(box,header,environment(),box.otherVersion());
        TerrainPages<Integer> decoded = decodePages(region,cells.grid(),receiver,mapping,i -> exclusions.skips(cells.get(i)));
        if (receiver) {
            NBTTagList pages = region.getTagList("pages", 10);
            for (int i = 0; i < cells.size(); i++) if (decoded.state(i) == null && !exclusions.skips(cells.get(i))) {
                NBTTagList palette = pages.getCompoundTagAt(cells.grid().number(i)).getTagList("palette", 10);
                exclusions.preserve(cells.get(i), palette.getCompoundTagAt(decoded.id(i)).getString("Name"));
            }
        }
        return decoded;
    }

    BoxMigration.Exclusions verify(byte[] encoded) throws IOException { read(encoded); return exclusions; }

    private boolean installed(int x,int y,int z,int state) {
        return LegacyStates.matches(LegacyBlocks.block(world,x,y,z),LegacyBlocks.meta(world,x,y,z),state);
    }

    void apply(byte[] encoded, BoxMigration.Exclusions retained,BoxMigration.Installation installation) throws IOException {
        boolean seed = retained != null;
        if (seed != (box.special() == BoxMigration.migration(box))) throw new IOException("迁移目标与写权不符");
        if (!seed && !installation.retry() && bounds.takesMaterials()) LegacyBlocks.checkEvents(world, box.manifest());
        TerrainPages<Integer> batch = read(encoded);
        if (seed) retained.requireAll(exclusions);
        box.requireEmptyProxies();
        if (!seed) for (int i=0; i<cells.size(); i++) {
            long p = cells.get(i);
            if (exclusions.skips(p)) continue;
            if (bounds.takesMaterials() && !LegacyBlocks.material(world,ZoneCells.x(p),ZoneCells.y(p),ZoneCells.z(p),batch.state(i))) {
                exclusions.preserve(p,"目标无法安全表示的状态");
                continue;
            }
            if (installation.retry() && installed(ZoneCells.x(p),ZoneCells.y(p),ZoneCells.z(p),batch.state(i))) continue;
            Block current = LegacyBlocks.block(world,ZoneCells.x(p),ZoneCells.y(p),ZoneCells.z(p));
            if (current != LegacyBlocks.AIR && current != LegacyContent.PROXY)
                throw BlockOperation.occupied(p,LegacyBlocks.name(current));
        }
        for (ChunkKey key : bounds.columns()) {
            for (TileEntity tile : LegacyBlocks.tiles(LegacyBlocks.chunk(world, key.x, key.z))) {
                long p = LegacyBlocks.position(tile);
                if (!bounds.ownsBlock(ZoneCells.x(p), ZoneCells.y(p), ZoneCells.z(p))
                        || seed && retained.skips(p) || exclusions.skips(p)) continue;
                if (!(tile instanceof LegacyProxyTile))
                    throw BoxMigration.Declined.local("目标已有原生方块实体 (" + ZoneCells.x(p) + ", " + ZoneCells.y(p) + ", " + ZoneCells.z(p) + ")");
                if (((LegacyProxyTile)tile).hasCustody()) throw new BoxMigration.Declined("迁移范围仍有代理资源，须先取回");
            }
        }
        if (!seed) {
            mapping.preview(box,exclusions);
            if (requiredRemainder != null) exclusions.requireRemainder(requiredRemainder);
            installation.begin(exclusions,mapping.targetStamp());
        }
        if (!seed) BoxBiomes.install(box, biomes);
        for (int i = 0; i < cells.size(); i++) {
            long p = cells.get(i);
            if ((seed ? retained : exclusions).skips(p)) continue;
            int x = ZoneCells.x(p), y = ZoneCells.y(p), z = ZoneCells.z(p);
            if (seed) {
                int flags = batch.proxy(i);
                box.retire(x,y,z,flags);
            } else {
                int state = batch.state(i);
                if (!installed(x,y,z,state)) LegacyStates.install(box, x, y, z, state);
            }
        }
    }

    void retire(BoxMigration.Exclusions retained, BlockBoxManifest next) throws IOException {
        box.requireEmptyProxies();
        for (long p : cells) if (!retained.skips(p)) box.place(ZoneCells.x(p), ZoneCells.y(p), ZoneCells.z(p), LegacyBlocks.AIR, 0);
        ZoneSpatialIndex after = next.bounds().spatial(0,256);
        for (ZoneSpatialIndex.Slice slice : box.manifest().bounds().spatial(0,256).sections()) {
            BitSet removed = slice.retiredExterior(after);
            for (int i = removed.nextSetBit(0); i >= 0; i = removed.nextSetBit(i + 1)) {
                int x = slice.section.blockX(i), y = slice.section.blockY(i), z = slice.section.blockZ(i);
                if (LegacyBlocks.block(world, x, y, z) == LegacyContent.PROXY) box.place(x,y,z,LegacyBlocks.AIR,0);
            }
        }
    }
}
