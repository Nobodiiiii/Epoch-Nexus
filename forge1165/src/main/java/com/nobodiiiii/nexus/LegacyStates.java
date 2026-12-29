package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.BlockContext;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import net.minecraft.block.*;
import net.minecraft.state.Property;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.registries.ForgeRegistries;
import java.io.IOException;
import java.util.*;

/** Registry IDs are transient lookup keys. Only names and properties enter the shared palette. */
final class LegacyStates {
    private LegacyStates() {}
    static MigrationRules.Environment environment(String loader) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Object block : LegacyBlocks.registry()) names.add(LegacyBlocks.name((Block)block));
        java.util.Map<String,String> mods = LegacyBlocks.mods();
        return new MigrationRules.Environment(LegacyBindings.VERSION,loader,mods,
            com.nobodiiiii.nexus.bridge.MappingCatalog.fingerprint(LegacyBindings.VERSION,loader,mods,names));
    }
    static java.util.concurrent.CompletableFuture<String> export(String loader) {
        com.nobodiiiii.nexus.bridge.MappingCatalog catalog = new com.nobodiiiii.nexus.bridge.MappingCatalog(environment(loader));
        for (Object value : LegacyBlocks.registry()) {
            Block block = (Block)value;
            String name = LegacyBlocks.name(block);
            catalog.properties(name,REGISTRY.schema(name),block.getStateDefinition().getPossibleStates()
                .stream().anyMatch(BlockState::hasTileEntity));
        }
        return catalog.export();
    }
    static int code(Block block, int state) { return state; }
    static LegacyPalette.State capture(int id, int x, int y, int z, BlockContext.Lookup lookup) throws IOException {
        return raw(id);
    }
    static LegacyPalette.State raw(int id) throws IOException {
        BlockState state = Block.stateById(id);
        if (Block.getId(state) != id || state.hasTileEntity()) throw new IOException("Invalid native terrain state " + id);
        Map<String,String> properties = new TreeMap<>();
        for (Property<?> property : state.getProperties()) properties.put(property.getName(), value(state,property));
        return new LegacyPalette.State(LegacyBlocks.name(state.getBlock()), properties);
    }
    private static <T extends Comparable<T>> String value(BlockState state, Property<T> key) {
        return key.getName(state.getValue(key));
    }
    static LegacyPalette.State transfer(Block block,int state,int x,int y,int z,BlockContext.Lookup lookup) throws IOException {
        if (Block.stateById(state).getBlock() != block) throw new IOException("原生方块状态无法回读");
        return raw(state);
    }
    static final MigrationRules.Registry<Integer> REGISTRY = new MigrationRules.Registry<Integer>() {
        @Override @SuppressWarnings({"rawtypes","unchecked"})
        public Map<String,Set<String>> schema(String name) {
            ResourceLocation key = ResourceLocation.tryParse(name);
            if (key == null || !ForgeRegistries.BLOCKS.containsKey(key)) return null;
            Block block = ForgeRegistries.BLOCKS.getValue(key);
            Map<String,Set<String>> result = new TreeMap<>();
            for (Property property : block.getStateDefinition().getProperties()) {
                Set<String> values = new TreeSet<>();
                for (Object value : property.getPossibleValues()) values.add(property.getName((Comparable)value));
                result.put(property.getName(),values);
            }
            return result;
        }
        @Override public Integer construct(MigrationRules.State state) {
            if (state.meta() >= 0) return null;
            try {
                int id = materialize(new LegacyPalette.State(state.block(),state.properties()));
                LegacyPalette.State result = raw(id);
                return result.name().equals(state.block()) && result.properties().equals(state.properties()) ? id : null;
            } catch (IOException | IllegalArgumentException invalid) { return null; }
        }
    };
    static int decode(LegacyPalette.State entry) throws IOException {
        if (!entry.name().startsWith("minecraft:")) throw new IOException("此读取路径只接受原版方块");
        return materialize(entry);
    }
    private static int materialize(LegacyPalette.State entry) throws IOException {
        ResourceLocation key = ResourceLocation.tryParse(entry.name());
        if (key == null || !ForgeRegistries.BLOCKS.containsKey(key))
            throw new IOException("目标版本缺少原生方块 " + key);
        Block block = ForgeRegistries.BLOCKS.getValue(key);
        if (block == LegacyContent.PROXY) throw new IOException("不能接管代理方块");
        BlockState state = block.defaultBlockState();
        for (Map.Entry<String,String> pair : entry.properties().entrySet()) {
            Property<?> property = block.getStateDefinition().getProperty(pair.getKey());
            if (property == null) throw new IOException("目标版本缺少方块属性 " + pair.getKey());
            state = with(state, property, pair.getValue());
        }
        int id = Block.getId(state);
        if (state.hasTileEntity() || Block.stateById(id) != state) throw new IOException("须保留原生方块 " + key);
        return id;
    }
    private static <T extends Comparable<T>> BlockState with(BlockState state, Property<T> property, String value) throws IOException {
        return state.setValue(property, property.getValue(value).orElseThrow(() -> new IOException("无效方块属性值 " + value)));
    }
    static boolean matches(Block current,int state,int id) {
        return state == id && current == Block.stateById(id).getBlock();
    }
    static void install(LegacyBox box, int x, int y, int z, int id) throws IOException {
        BlockState state=Block.stateById(id);
        box.projection.write(com.nobodiiiii.nexus.zone.ZoneCells.pack(x,y,z),state,
            () -> LegacyBlocks.replace(box.world,x,y,z,state.getBlock(),id));
        if (!matches(LegacyBlocks.block(box.world,x,y,z),LegacyBlocks.meta(box.world,x,y,z),id))
            throw new IOException("原生方块写入回读不符 ("+x+", "+y+", "+z+")");
    }
}
