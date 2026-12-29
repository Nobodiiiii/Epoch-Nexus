package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.network.play.server.SChunkDataPacket;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.registry.Registry;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeContainer;
import net.minecraft.world.biome.provider.OverworldBiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.server.ServerWorld;
import java.lang.reflect.Field;
import java.util.*;

final class NativeBoxBiomes implements BiomeGrid.Access {
    private final ServerWorld world;
    private final Map<String,Biome> names = new HashMap<>();
    private final Map<Biome,String> keys = new IdentityHashMap<>();
    private final Registry<Biome> registry;
    private OverworldBiomeProvider generator;

    NativeBoxBiomes(ServerWorld world) {
        this.world = world;
        registry = world.registryAccess().registryOrThrow(Registry.BIOME_REGISTRY);
        for (ResourceLocation key : registry.keySet()) {
            Biome value = registry.get(key);
            names.put(key.toString(), value);
            keys.put(value, key.toString());
        }
    }

    @Override public Set<String> registry() { return names.keySet(); }

    @Override public BiomeGrid read(ChunkKey key) {
        BiomeContainer values = LegacyBlocks.chunk(world, key.x, key.z).getBiomes();
        String[] cells = new String[BiomeGrid.QUART_256];
        for (int i = 0; i < cells.length; i++)
            cells[i] = Objects.requireNonNull(keys.get(values.getNoiseBiome(i & 3, i >> 4, i >> 2 & 3)), "Unregistered biome");
        return new BiomeGrid(key, cells);
    }

    @Override public String natural(int x, int y, int z) {
        if (generator == null) generator = new OverworldBiomeProvider(world.getSeed(), false, false, registry);
        return keys.get(generator.getNoiseBiome(x >> 2, y >> 2, z >> 2));
    }

    // 1.16 exposes neither a setter nor a mutable palette. Identify the native field by type across mappings.
    private static final Field CONTAINER = container();
    private static Field container() {
        for (Field field : Chunk.class.getDeclaredFields()) if (field.getType() == BiomeContainer.class) {
            field.setAccessible(true);
            return field;
        }
        throw new IllegalStateException("Missing native biome container");
    }

    @Override public void write(BiomeGrid grid) {
        Chunk chunk = LegacyBlocks.chunk(world, grid.key().x, grid.key().z);
        Biome[] values = new Biome[BiomeGrid.QUART_256];
        for (int i = 0; i < values.length; i++) values[i] = names.get(grid.names()[i]);
        try { CONTAINER.set(chunk, new BiomeContainer(registry, values)); }
        catch (IllegalAccessException failed) { throw new IllegalStateException(failed); }
        chunk.markUnsaved();
        world.getChunkSource().chunkMap.getPlayers(chunk.getPos(), false)
            .forEach(player -> player.connection.send(new SChunkDataPacket(chunk, 65535)));
    }
}
