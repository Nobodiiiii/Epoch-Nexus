package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxyBlockFlags.CollisionShape;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.util.AxisAlignedBB;
import java.io.IOException;
import java.util.Set;

final class LegacyBlocks {
    static Runnable restorePoint(WorldServer w, long at) {
        net.minecraftforge.common.util.BlockSnapshot snapshot = w.capturedBlockSnapshots.get(w.capturedBlockSnapshots.size() - 1);
        if (ZoneCells.pack(snapshot.x, snapshot.y, snapshot.z) != at) throw new IllegalStateException("Placement snapshot changed");
        int expected = LegacyBlockAccess.pack(snapshot.getReplacedBlock(), snapshot.meta);
        return () -> {
            w.restoringBlockSnapshots = true;
            try {
                if (stored(w, snapshot.x, snapshot.y, snapshot.z) != expected && !snapshot.restore(true, false))
                    throw new IllegalStateException("Cannot restore captured block " + snapshot.x + "," + snapshot.y + "," + snapshot.z);
            } finally { w.restoringBlockSnapshots = false; }
        };
    }

    static int stored(WorldServer world, int x, int y, int z) {
        ZoneWorld owner = ZoneWorld.of(world);
        if (owner == null) return LegacyBlockAccess.pack(world.getBlock(x, y, z), world.getBlockMetadata(x, y, z));
        owner.raw++;
        try { return LegacyBlockAccess.pack(world.getBlock(x, y, z), world.getBlockMetadata(x, y, z)); }
        finally { owner.raw--; }
    }

    static final Block AIR = Blocks.air;
    private LegacyBlocks() {}

    static final class Events {
        static final java.lang.reflect.Field QUEUE = com.nobodiiiii.nexus.bridge.NativeField.find("block events",WorldServer.class,
            "blockEventQueue","field_147490_S");
    }

    static void checkEvents(WorldServer world, com.nobodiiiii.nexus.box.BlockBoxManifest manifest)
            throws IOException {
        com.nobodiiiii.nexus.box.PendingBlockEvents.check(world,Events.QUEUE,net.minecraft.block.BlockEventData.class,
            e -> ZoneCells.pack(e.func_151340_a(),e.func_151342_b(),e.func_151341_c()),manifest);
    }

    static boolean material(WorldServer world,int x,int y,int z,int code) {
        if (code == 0) return true;
        Block block = Block.getBlockById(code >> 4);
        return block != null && com.nobodiiiii.nexus.box.BlockOperation.independent(block.isNormalCube(),
            block.getMobilityFlag()==0 && block.getBlockHardness(world,x,y,z)>=0,
            !block.getMaterial().isLiquid(), !block.canProvidePower(), block.hasTileEntity(code & 15));
    }

    @SuppressWarnings("unchecked")
    static Set<String> keys(NBTTagCompound data) { return data.func_150296_c(); }
    static String name(Block block) { return String.valueOf(Block.blockRegistry.getNameForObject(block)); }
    static Iterable<?> registry() { return Block.blockRegistry; }
    static java.util.Map<String,String> mods() {
        java.util.Map<String,String> values = new java.util.TreeMap<>();
        for (cpw.mods.fml.common.ModContainer mod : cpw.mods.fml.common.Loader.instance().getActiveModList())
            values.put(mod.getModId(),mod.getVersion());
        return values;
    }

    static Block registered(String name) { return (Block)Block.blockRegistry.getObject(name); }

    static void pending(WorldServer w, int cx, int cz, com.nobodiiiii.nexus.zone.ZoneSpatialIndex area,
                        com.nobodiiiii.nexus.zone.ZoneCells.Builder result) {
        java.util.List<?> pending = w.getPendingBlockUpdates(chunk(w,cx,cz),false);
        if (pending == null) return;
        for (Object value : pending) {
            net.minecraft.world.NextTickListEntry tick = (net.minecraft.world.NextTickListEntry)value;
            if (area.owns(tick.xCoord,tick.yCoord,tick.zCoord))
                result.set(com.nobodiiiii.nexus.zone.ZoneCells.pack(tick.xCoord,tick.yCoord,tick.zCoord),true);
        }
    }

    static boolean loaded(WorldServer w, int cx, int cz) { return w.getChunkProvider().chunkExists(cx, cz); }
    static Chunk chunk(WorldServer w, int cx, int cz) { return w.getChunkFromChunkCoords(cx, cz); }
    @SuppressWarnings("unchecked")
    static Iterable<TileEntity> tiles(Chunk chunk) { return chunk.chunkTileEntityMap.values(); }
    static long position(TileEntity tile) { return ZoneCells.pack(tile.xCoord, tile.yCoord, tile.zCoord); }
    static void dirty(Chunk chunk) { chunk.setChunkModified(); }
    static Block block(WorldServer w, int x, int y, int z) { return LegacyBlockAccess.blockOf(stored(w, x, y, z)); }
    static int meta(WorldServer w, int x, int y, int z) { return LegacyBlockAccess.metaOf(stored(w, x, y, z)); }
    static boolean opaque(WorldServer w, int x, int y, int z) { return block(w, x, y, z).isOpaqueCube(); }
    static TileEntity tile(WorldServer w, int x, int y, int z) { return w.getTileEntity(x, y, z); }
    /** A shared numeric block ID does not guarantee that the older registry has the material variant. */
    static boolean variant(Block block, int meta) {
        if (meta == 0) return true;
        int base = Block.getIdFromBlock(block) << 4;
        String target;
        try {
            target = LegacyPalette.itemName(base | meta);
            if (LegacyPalette.itemName(base).equals(target)) return true;
        } catch (IOException unmapped) { return false; }
        net.minecraft.item.Item item = net.minecraft.item.Item.getItemFromBlock(block);
        if (item == null || !item.getHasSubtypes()) return false;
        java.util.List<net.minecraft.item.ItemStack> variants = new java.util.ArrayList<>();
        block.getSubBlocks(item, block.getCreativeTabToDisplayOn(), variants);
        for (net.minecraft.item.ItemStack stack : variants) {
            if (stack.getItem() != item || stack.getItemDamage() < 0 || stack.getItemDamage() > 15) continue;
            try {
                if (LegacyPalette.itemName(base | stack.getItemDamage()).equals(target)) return true;
            } catch (IOException absent) { /* Item metadata can also describe a non-placeable variant. */ }
        }
        return false;
    }
    /** World metadata and creative inventory variants are different domains.
     * In particular, some oriented blocks have no valid zero metadata at all.
     * Only use item evidence for a material change, never to validate placement
     * bits. A newer material on an old single-material ID must still be rejected. */
    static boolean supports(Block block, int meta) {
        if (meta<0 || meta>15 || block.hasTileEntity(meta)) return false;
        int base=Block.getIdFromBlock(block)<<4;
        LegacyPalette.State state;
        try { state=LegacyPalette.raw(base | meta); }
        catch (IOException unknown) { return false; }
        LegacyPalette.State first;
        try { first=LegacyPalette.raw(base); }
        catch (IOException noZero) { return true; }
        if (first.name().equals(state.name())) return true;
        if (!first.properties().isEmpty() && first.properties().keySet().equals(state.properties().keySet()))
            return true;
        net.minecraft.item.Item item=net.minecraft.item.Item.getItemFromBlock(block);
        if (item==null || !item.getHasSubtypes()) return false;
        // The creative list of some variants depends on the client icon atlas.
        // A distinct native subtype name is available even before textures load.
        if (item.getMetadata(meta)==meta && !item.getUnlocalizedName(new net.minecraft.item.ItemStack(item,1,meta))
                .equals(item.getUnlocalizedName(new net.minecraft.item.ItemStack(item,1,0)))) return true;
        return variant(block,meta);
    }
    static boolean acceptsMetadata(Block block,int meta) {
        return meta >= 0 && meta < 16 && !block.hasTileEntity(meta)
            && (!name(block).startsWith("minecraft:") || supports(block,meta));
    }
    static void replace(WorldServer w, int x, int y, int z, Block next, int meta) throws IOException {
        if (block(w,x,y,z) != next) w.removeTileEntity(x, y, z);
        if (!w.setBlock(x, y, z, next, meta, 2) && (block(w,x,y,z) != next || meta(w,x,y,z) != meta))
            throw new IOException("无法写入原生时区方块 " + x + "," + y + "," + z);
    }
    static boolean hasEntity(Block block, int meta) { return block.hasTileEntity(meta); }
    static boolean emptyShape(AxisAlignedBB box) {
        final double epsilon = 1.0E-7;
        return box.maxX-box.minX < epsilon || box.maxY-box.minY < epsilon || box.maxZ-box.minZ < epsilon;
    }
    static ProxyBlockFlags meshLiquid(Block block,int metadata) {
        // RenderBlocks.getLiquidHeight tests the material and reads the entire metadata nibble.
        Material material=block.getMaterial();
        return material==Material.water || material==Material.lava
            ? ProxyBlockFlags.liquid(material==Material.lava,metadata) : null;
    }

    static ProxyBlockFlags flags(WorldServer w, int x, int y, int z, boolean boundary) {
        int packed = stored(w, x, y, z);
        Block b = LegacyBlockAccess.blockOf(packed);
        int mVal = LegacyBlockAccess.metaOf(packed);
        if (b == AIR || b == LegacyContent.PROXY || b.isAir(w, x, y, z)) return ProxyBlockFlags.AIR;
        Material m = b.getMaterial();
        if (m == Material.water || m == Material.lava) return ProxyBlockFlags.liquid(m == Material.lava, mVal);
        AxisAlignedBB a = b.getCollisionBoundingBoxFromPool(w, x, y, z);
        CollisionShape shape = a == null || emptyShape(a) ? CollisionShape.PASSABLE :
            a.maxY <= y + .5 ? CollisionShape.SLAB_BOTTOM : a.minY >= y + .5 ? CollisionShape.SLAB_TOP : CollisionShape.FULL;
        int light = Math.max(0, Math.min(15, b.getLightValue(w, x, y, z)));
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, shape, b.getLightOpacity(w, x, y, z) >= 15, light, 0);
    }
}
