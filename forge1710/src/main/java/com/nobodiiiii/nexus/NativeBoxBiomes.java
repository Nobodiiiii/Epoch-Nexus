package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.bridge.BiomeCompatibility;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.biome.WorldChunkManager;
import net.minecraft.network.play.server.S26PacketMapChunkBulk;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.*;

final class NativeBoxBiomes implements BiomeGrid.Access {
    private final WorldServer world;
    private final String[] names;
    private final Map<String,Integer> ids = new HashMap<>();
    private WorldChunkManager generator;
    private Method wideWriter;

    NativeBoxBiomes(WorldServer world) {
        this(world, BiomeGenBase.getBiomeGenArray());
    }

    NativeBoxBiomes(WorldServer world, BiomeGenBase[] registry) {
        this.world = world;
        // All bits set denotes an uninitialized cell in the native byte or short grid.
        int unset = registry.length <= 256 ? 0xff : registry.length <= 65536 ? 0xffff : Integer.MAX_VALUE;
        names = new String[registry.length];
        for (int id = 0; id < Math.min(registry.length, unset); id++) {
            BiomeGenBase biome = registry[id];
            if (biome == null) continue;
            names[id] = BiomeCompatibility.legacyName(id, Objects.toString(biome.biomeName, ""));
            ids.put(names[id], id);
        }
    }

    @Override public Set<String> registry() { return ids.keySet(); }

    @Override public BiomeGrid read(ChunkKey key) {
        Chunk chunk = LegacyBlocks.chunk(world, key.x, key.z);
        WorldChunkManager manager = world.getWorldChunkManager();
        String[] cells = new String[BiomeGrid.FLAT];
        for (int i = 0; i < cells.length; i++) {
            int id = chunk.getBiomeGenForWorldCoords(i & 15, i >> 4, manager).biomeID;
            cells[i] = Objects.requireNonNull(names[id], "Unregistered biome");
        }
        return new BiomeGrid(key, cells);
    }

    @Override public String natural(int x, int y, int z) {
        if (generator == null) generator = new WorldChunkManager(world.getSeed(), WorldType.DEFAULT);
        return names[generator.getBiomeGenAt(x,z).biomeID];
    }

    // 1.7 has no per-cell setter. Accept only a unique public biome array property
    // that can represent the whole registry, even when this column only contains low IDs.
    private Method findWideWriter(Class<?> type) {
        Method found = null;
        for (Method method : type.getMethods()) {
            String name = method.getName();
            if (!name.startsWith("setBiome") || !name.endsWith("Array") || Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != void.class || method.getParameterCount() != 1) continue;
            Class<?> array = method.getParameterTypes()[0];
            if (array != int[].class && (array != short[].class || names.length > 65536)) continue;
            try {
                Method getter = type.getMethod("get" + name.substring(3));
                if (getter.getReturnType() != array || Modifier.isStatic(getter.getModifiers())) continue;
            } catch (NoSuchMethodException missing) { continue; }
            if (found != null) throw new IllegalStateException("Ambiguous native biome storage");
            found = method;
        }
        if (found == null) throw new IllegalStateException("No native biome writer for registry size " + names.length);
        return found;
    }

    private void replace(Chunk chunk, String[] cells) {
        if (cells.length != BiomeGrid.FLAT) throw new IllegalArgumentException("Expected a flat biome grid");
        if (names.length > 256 && (wideWriter == null || !wideWriter.getDeclaringClass().isInstance(chunk)))
            wideWriter = findWideWriter(chunk.getClass());
        Object values = wideWriter == null ? new byte[BiomeGrid.FLAT]
            : wideWriter.getParameterTypes()[0] == short[].class ? new short[BiomeGrid.FLAT] : new int[BiomeGrid.FLAT];
        for (int i = 0; i < cells.length; i++) {
            Integer id = ids.get(cells[i]);
            if (id == null) throw new IllegalArgumentException("Unregistered biome " + cells[i]);
            if (values instanceof byte[]) ((byte[])values)[i] = id.byteValue();
            else if (values instanceof short[]) ((short[])values)[i] = id.shortValue();
            else ((int[])values)[i] = id;
        }
        try {
            if (wideWriter == null) chunk.setBiomeArray((byte[])values);
            else wideWriter.invoke(chunk, values);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot write native biomes", failure);
        }
    }

    // Biomes arrive before the terrain batch. A ground-up S21 with no nonempty
    // sections means UNLOAD in 1.7. Use the same bulk path as a first watch,
    // which keeps even an all-air column available for subsequent block deltas.
    static S26PacketMapChunkBulk biomePacket(Chunk chunk) {
        return new S26PacketMapChunkBulk(Collections.singletonList(chunk));
    }

    @Override public void write(BiomeGrid grid) {
        ChunkKey key = grid.key();
        Chunk chunk = LegacyBlocks.chunk(world, key.x, key.z);
        replace(chunk, grid.names());
        LegacyBlocks.dirty(chunk);
        for (Object entity : world.playerEntities) {
            if (!(entity instanceof EntityPlayerMP)) continue;
            EntityPlayerMP player = (EntityPlayerMP) entity;
            if (world.getPlayerManager().isPlayerWatchingChunk(player, key.x, key.z))
                player.playerNetServerHandler.sendPacket(biomePacket(chunk));
        }
    }
}
