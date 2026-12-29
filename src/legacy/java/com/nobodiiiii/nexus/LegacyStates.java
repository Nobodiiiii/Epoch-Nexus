package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.BlockContext;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import java.io.IOException;

/** Numeric vanilla state IDs are local to the two pre-flattening registries. */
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
            int normal = 0, tiles = 0;
            for (int meta=0; meta<16; meta++) {
                try {
                    if (LegacyBlocks.hasEntity(block,meta)) tiles |= 1<<meta;
                    else if (LegacyBlocks.acceptsMetadata(block,meta)) normal |= 1<<meta;
                } catch (RuntimeException unavailable) { /* not a defined metadata value */ }
            }
            catalog.metadata(name,normal,tiles);
        }
        return catalog.export();
    }

    static int code(Block block, int metadata) throws IOException {
        int id = Block.getIdFromBlock(block);
        if (id < 0 || id > 255 || metadata < 0 || metadata > 15)
            throw new IOException("无效的原生方块编号或元数据 " + LegacyBlocks.name(block));
        return (id << 4) | metadata;
    }

    static LegacyPalette.State raw(int code) throws IOException { return LegacyPalette.raw(code); }
    static LegacyPalette.State capture(int code, int x, int y, int z, BlockContext.Lookup lookup) throws IOException {
        return LegacyPalette.capture(code, x, y, z, lookup);
    }

    static LegacyPalette.State transfer(Block block,int meta,int x,int y,int z,BlockContext.Lookup lookup) throws IOException {
        String name = LegacyBlocks.name(block);
        if (meta < 0 || meta > 15 || LegacyBlocks.registered(name) != block)
            throw new IOException("方块注册名或 metadata 不可回读");
        if (!name.startsWith("minecraft:"))
            return new LegacyPalette.State(name,java.util.Collections.emptyMap(),name,meta);
        LegacyPalette.State state = capture(code(block,meta),x,y,z,lookup);
        return new LegacyPalette.State(state.name(),state.properties(),name,meta);
    }

    static final MigrationRules.Registry<Integer> REGISTRY = new MigrationRules.Registry<Integer>() {
        @Override public java.util.Map<String,java.util.Set<String>> schema(String name) { return LegacyPalette.schema(name); }
        @Override public Integer construct(MigrationRules.State state) {
            try {
                if (state.meta() < 0) {
                    if (!state.vanilla()) return null;
                    return decode(new LegacyPalette.State(state.block(),state.properties()));
                }
                Block block = LegacyBlocks.registered(state.block());
                if (block == null || block == LegacyContent.PROXY || !state.block().equals(LegacyBlocks.name(block))
                    || !LegacyBlocks.acceptsMetadata(block,state.meta())) return null;
                int id = Block.getIdFromBlock(block);
                if (id < 0 || Block.getBlockById(id) != block) return null;
                return (id << 4) | state.meta();
            } catch (IOException | IllegalArgumentException invalid) { return null; }
        }
    };

    static boolean matches(Block current,int meta,int state) {
        return current == Block.getBlockById(state >> 4) && meta == (state & 15);
    }

    static void install(LegacyBox box, int x, int y, int z, int state) throws IOException {
        Block block = Block.getBlockById(state >> 4);
        box.projection.write(ZoneCells.pack(x,y,z),block,() ->
            LegacyBlocks.replace(box.world,x,y,z,block,state & 15));
        if (!matches(LegacyBlocks.block(box.world,x,y,z),LegacyBlocks.meta(box.world,x,y,z),state))
            throw new IOException("原生方块写入回读不符 (" + x + ", " + y + ", " + z + ")");
    }

    static int decode(LegacyPalette.State state) throws IOException {
        // A palette entry can have several equivalent encodings. The target
        // registry decides which of them survives a native metadata round trip.
        return LegacyPalette.project(state,id -> {
            Block block = Block.getBlockById(id >> 4);
            if (block == null || Block.getIdFromBlock(block) != id >> 4 || !LegacyBlocks.name(block).startsWith("minecraft:"))
                return false;
            try { return LegacyBlocks.supports(block,id & 15); }
            catch (IllegalArgumentException invalid) { return false; }
        });
    }
}
