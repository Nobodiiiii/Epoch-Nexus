package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.bridge.BiomeCompatibility;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.init.Blocks;
import net.minecraft.network.play.server.S21PacketChunkData;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.biome.WorldChunkManager;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import java.util.Arrays;
import java.util.Collections;

/** Exercise both native ID widths without registering new biomes in the game. */
final class NativeBiomeAudit {
    private static final ChunkKey KEY = new ChunkKey(5,-6);

    private static final class Level extends WorldServer {
        Chunk column;
        private Level() { super(null,null,"",0,null,null); }
        @Override public Chunk getChunkFromChunkCoords(int x, int z) {
            if (x != KEY.x || z != KEY.z) throw new AssertionError("Wrong biome column");
            return column;
        }
        @Override public WorldChunkManager getWorldChunkManager() { return null; }
        @Override public void func_147479_m(int x, int y, int z) {}
    }

    private static void skylight(Level world) {
        // Two roofs of identical collision shape over Y=57. Only one blocks light.
        Chunk column = new Chunk(world, KEY.x, KEY.z) {
            @Override public net.minecraft.block.Block getBlock(int x, int y, int z) {
                return y == 68 ? LegacyContent.PROXY : Blocks.air;
            }
        };
        world.column = column;
        column.getBlockStorageArray()[3] = new ExtendedBlockStorage(48, true);
        column.getBlockStorageArray()[4] = new ExtendedBlockStorage(64, true);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
            column.getBlockStorageArray()[4].setExtBlockMetadata(x, 4, z, LegacyPlatform.proxyShape(1, x < 8));
        column.generateSkylightMap();
        if (column.getBlockLightValue(0, 57, 4, 0) != 0 || column.getBlockLightValue(15, 57, 4, 0) != 15
                || column.getBlockLightValue(0, 69, 4, 0) != 15 || column.getHeightValue(0, 4) != 69)
            throw new AssertionError("Projected roof lost native skylight contrast");
        System.out.println("PASS 1.7.10 native sky map, opaque cave roof and transparent neighbour");
    }

    private static final class Client extends WorldClient {
        Chunk column;
        private Client() { super(null,null,0,null,null); }
        @Override public void doPreChunk(int x, int z, boolean load) {
            if (x != KEY.x || z != KEY.z) throw new AssertionError("Wrong client column");
            column = load ? new Chunk(this,x,z) : null;
        }
        @Override public Chunk getChunkFromChunkCoords(int x, int z) {
            if (column == null || x != KEY.x || z != KEY.z) throw new AssertionError("Missing client column");
            return column;
        }
        @Override public void markBlockRangeForRenderUpdate(int x, int y, int z, int x1, int y1, int z1) {}
    }

    private static void emptyColumn(Chunk source) throws Exception {
        Client client = (Client) NativeTerrainFixture.allocate(Client.class);
        java.lang.reflect.Field provider = World.class.getField("provider");
        provider.setAccessible(true);
        provider.set(source.worldObj, new WorldProviderSurface());
        provider.set(client, new WorldProviderSurface());
        NetHandlerPlayClient handler = (NetHandlerPlayClient) NativeTerrainFixture.allocate(NetHandlerPlayClient.class);
        java.lang.reflect.Field level = NetHandlerPlayClient.class.getDeclaredField("clientWorldController");
        level.setAccessible(true);
        level.set(handler, client);
        client.doPreChunk(KEY.x, KEY.z, true);
        handler.handleChunkData(new S21PacketChunkData(source, true, 65535));
        if (client.column != null) throw new AssertionError("Expected vanilla empty S21 unload");
        client.doPreChunk(KEY.x, KEY.z, true);
        handler.handleMapChunkBulk(NativeBoxBiomes.biomePacket(source));
        if (client.column == null || !Arrays.equals(source.getBiomeArray(), client.column.getBiomeArray())
                || client.column.getBlockLightValue(2, 73, 4, 0) != 15)
            throw new AssertionError("Biome refresh unloaded an empty watched column");
        ExtendedBlockStorage section = new ExtendedBlockStorage(48, true);
        source.getBlockStorageArray()[3] = section;
        section.func_150818_a(2, 9, 4, Blocks.stone);
        handler.handleChunkData(new S21PacketChunkData(source, false, 1 << 3));
        if (client.column.getBlock(2, 57, 4) != Blocks.stone)
            throw new AssertionError("Missing terrain delta after biome refresh");
        System.out.println("PASS 1.7.10 native client keeps empty biome column and applies later underground terrain");
    }

    public static final class WideChunk extends Chunk {
        final BiomeGenBase[] registry;
        short[] values = new short[BiomeGrid.FLAT];
        WideChunk(Level level, BiomeGenBase[] registry) {
            super(level,KEY.x,KEY.z);
            this.registry = registry;
        }
        @Override public byte[] getBiomeArray() { throw new AssertionError("Narrow biome read"); }
        @Override public void setBiomeArray(byte[] data) { throw new AssertionError("Narrow biome write"); }
        @Override public BiomeGenBase getBiomeGenForWorldCoords(int x, int z, WorldChunkManager manager) {
            return registry[values[z * 16 + x] & 0xffff];
        }
        public short[] getBiomeIdArray() { return values; }
        public void setBiomeIdArray(short[] data) { values = data; }
    }

    static void run() throws Exception {
        Level world = (Level)NativeTerrainFixture.allocate(Level.class);
        world.playerEntities = Collections.emptyList();
        world.column = new Chunk(world,KEY.x,KEY.z);
        NativeBoxBiomes standard = new NativeBoxBiomes(world);
        String[] names = new String[BiomeGrid.FLAT];
        Arrays.fill(names,"minecraft:plains");
        names[35] = "minecraft:sunflower_plains";
        standard.write(new BiomeGrid(KEY,names));
        if (!world.column.isModified || !Arrays.equals(names,standard.read(KEY).names()))
            throw new AssertionError("Vanilla biome round trip");
        emptyColumn(world.column);
        skylight(world);

        BiomeGenBase[] registry = Arrays.copyOf(BiomeGenBase.getBiomeGenArray(),65536);
        int[] ids = {255,256,40001,65534};
        for (int id : ids) registry[id] = new BiomeGenBase(id,false) {}.setBiomeName("Test" + id);
        NativeBoxBiomes extended = new NativeBoxBiomes(world,registry);
        WideChunk wide = new WideChunk(world,registry);
        world.column = wide;
        extended.write(new BiomeGrid(KEY,names));
        if (!wide.isModified || !Arrays.equals(names,extended.read(KEY).names()))
            throw new AssertionError("Low IDs still require the wide native grid");
        for (int i = 0; i < ids.length; i++) {
            wide.values[17+i] = (short)ids[i];
            names[17+i] = BiomeCompatibility.legacyName(ids[i],registry[ids[i]].biomeName);
        }
        BiomeGrid grid = extended.read(KEY);
        if (!Arrays.equals(names,grid.names())) throw new AssertionError("Truncated or transposed biome read");
        short[] expected = wide.values.clone();
        Arrays.fill(wide.values,(short)0);
        extended.write(grid);
        if (!Arrays.equals(expected,wide.values)) throw new AssertionError("Truncated biome write");
        grid.names()[255] = "unknown:biome";
        try { extended.write(grid); throw new AssertionError("Unknown biome accepted"); }
        catch (IllegalArgumentException expectedFailure) {
            if (!Arrays.equals(expected,wide.values)) throw new AssertionError("Partial biome write");
        }
        System.out.println("PASS 1.7.10 native biome reads and atomic writes for byte and unsigned short IDs");
    }
}
