package com.nobodiiiii.nexus.box;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.util.List;

/** Modern NBT bindings. Native block entities never enter the terrain stream. */
final class BoxTransferPages {
    static final class Builder {
        private final TerrainPages.Writer<BlockState> writer;
        private final ListTag pages = new ListTag();

        Builder(MigrationGrid grid) { writer = new TerrainPages.Writer<>(grid, this::append); }

        void add(BlockState state, int proxy) throws IOException {
            if (state.hasBlockEntity() || state.getBlock() instanceof ZoneProxyBlock)
                throw new IOException("原生方块实体和占位方块必须留在所属实例");
            writer.add(state, proxy);
        }

        private void append(MigrationGrid.Page address, List<BlockState> states, int[] words) {
            var page = new CompoundTag();
            page.putLong("section",address.address());
            page.putByteArray("mask",address.selection());
            var palette = new ListTag();
            for (var state : states) palette.add(NbtUtils.writeBlockState(state));
            page.put("palette", palette);
            page.putIntArray("data", words);
            pages.add(page);
        }

        void write(CompoundTag region) {
            writer.finish();
            region.putInt("format", TerrainPages.FORMAT);
            region.put("pages", pages);
        }
    }

    static TerrainPages<BlockState> read(CompoundTag region, MigrationGrid grid) throws IOException {
        return read(region, grid, false);
    }

    static TerrainPages<BlockState> read(CompoundTag region, MigrationGrid grid, boolean retainMissing) throws IOException {
        return read(region,grid,retainMissing,null,i -> false);
    }

    static TerrainPages<BlockState> read(CompoundTag region, MigrationGrid grid, boolean retainMissing,
            TerrainMapping<BlockState> mapping, java.util.function.IntPredicate skipped) throws IOException {
        var list = region.getList("pages", Tag.TAG_COMPOUND);
        if (region.contains("cells") || !region.contains("format", Tag.TAG_INT))
            throw new IOException("原生搬迁暂存格式不符");
        var registry = mapping == null ? new com.nobodiiiii.nexus.NativeTerrainRegistry() : null;
        return TerrainPages.read(grid, region.getInt("format"), list.size(), (n, address) -> {
            var page = list.getCompound(n);
            if (!page.contains("section",Tag.TAG_LONG) || !page.contains("mask",Tag.TAG_BYTE_ARRAY))
                throw new IOException("迁移页缺少区段坐标或选区位图");
            address.verify(page.getLong("section"),page.getByteArray("mask"));
            if (page.contains("tiles")) throw new IOException("请将方块实体留在所属版本的原生时区");
            var palette = page.getList("palette", Tag.TAG_COMPOUND);
            int[] words = page.getIntArray("data");
            var frequency = mapping == null ? null : mapping.frequencies(address,words,palette.size(),skipped);
            return new TerrainPages.Input<>(words, palette.size(), id -> {
                var entry = palette.getCompound(id);
                if (!entry.contains("Name",Tag.TAG_STRING) || entry.contains("Meta") != entry.contains("NativeName")
                    || entry.contains("Meta") && (!entry.contains("Meta",Tag.TAG_INT) || !entry.contains("NativeName",Tag.TAG_STRING))
                    || entry.contains("Properties") && !entry.contains("Properties", Tag.TAG_COMPOUND))
                    throw new IOException("原生方块名称或属性无效");
                if (mapping != null) return mapping.resolve(entry.getString("Name"),properties(entry),entry.getString("NativeName"),
                    entry.contains("Meta") ? entry.getInt("Meta") : -1,frequency[id]);
                BlockState state;
                try { state = BlockBoxMigrator.decode(entry,registry); }
                catch (IOException unsupported) {
                    if (!retainMissing) throw unsupported;
                    return null;
                }
                if (state.hasBlockEntity()) throw new IOException("请将方块实体留在所属版本的原生时区");
                return state;
            });
        });
    }

    static java.util.Map<String,String> properties(CompoundTag entry) throws IOException {
        var properties = entry.getCompound("Properties");
        var values = new java.util.TreeMap<String,String>();
        for (String name : properties.getAllKeys()) {
            if (!properties.contains(name,Tag.TAG_STRING)) throw new IOException("迁移属性必须为字符串");
            values.put(name,properties.getString(name));
        }
        return values;
    }

    private BoxTransferPages() {}
}
