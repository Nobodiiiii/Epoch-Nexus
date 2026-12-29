package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.layer.GenLayer;
import net.minecraft.world.gen.layer.IntCache;
import net.minecraft.util.math.BlockPos;
import net.minecraft.network.play.server.SPacketChunkData;
import java.util.*;

final class NativeBoxBiomes implements BiomeGrid.Access {
    private final WorldServer world;
    private final String[] names = new String[256];
    private final Map<String,Byte> ids = new HashMap<>();
    private GenLayer generator;

    NativeBoxBiomes(WorldServer world) {
        this.world = world;
        for (int id = 0; id < 255; id++) {
            Biome biome = Biome.getBiome(id);
            if (biome == null || biome.getRegistryName() == null) continue;
            names[id] = biome.getRegistryName().toString();
            ids.put(names[id], (byte) id);
        }
    }

    @Override public Set<String> registry() { return ids.keySet(); }

    @Override public BiomeGrid read(ChunkKey key) {
        Chunk chunk = LegacyBlocks.chunk(world, key.x, key.z);
        byte[] values = chunk.getBiomeArray();
        String[] cells = new String[BiomeGrid.FLAT];
        for (int i = 0; i < cells.length; i++) {
            int id = values[i] & 255;
            if (id == 255) id = Biome.getIdForBiome(chunk.getBiome(
                new BlockPos(key.x * 16 + (i & 15), 64, key.z * 16 + (i >> 4)), world.getBiomeProvider()));
            cells[i] = Objects.requireNonNull(names[id], "Unregistered biome");
        }
        return new BiomeGrid(key, cells);
    }

    @Override public String natural(int x, int y, int z) {
        if (generator == null) generator = GenLayer.initializeAllBiomeGenerators(world.getSeed(), WorldType.DEFAULT, null)[1];
        IntCache.resetIntCache();
        return names[generator.getInts(x,z,1,1)[0]];
    }

    @Override public void write(BiomeGrid grid) {
        ChunkKey key = grid.key();
        Chunk chunk = LegacyBlocks.chunk(world, key.x, key.z);
        byte[] values = new byte[BiomeGrid.FLAT];
        for (int i = 0; i < values.length; i++) values[i] = ids.get(grid.names()[i]);
        chunk.setBiomeArray(values);
        LegacyBlocks.dirty(chunk);
        int emptyLitMask = 0;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        for (int sy = 0; sy < sections.length; sy++) {
            if (sections[sy] != Chunk.NULL_BLOCK_STORAGE && sections[sy].isEmpty()) emptyLitMask |= 1 << sy;
        }
        for (Object entity : world.playerEntities) {
            if (!(entity instanceof EntityPlayerMP)) continue;
            EntityPlayerMP player = (EntityPlayerMP) entity;
            if (world.getPlayerChunkMap().isPlayerWatchingChunk(player, key.x, key.z)) {
                player.connection.sendPacket(new SPacketChunkData(chunk, 65535));
                if (emptyLitMask != 0) {
                    if (emptyLitMask == 65535) {
                        player.connection.sendPacket(new SPacketChunkData(chunk, 255));
                        player.connection.sendPacket(new SPacketChunkData(chunk, 65280));
                    } else {
                        player.connection.sendPacket(new SPacketChunkData(chunk, emptyLitMask));
                    }
                }
            }
        }
    }
}
