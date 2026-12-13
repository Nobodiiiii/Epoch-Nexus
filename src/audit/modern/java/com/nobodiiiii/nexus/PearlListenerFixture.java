package com.nobodiiiii.nexus;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gameevent.GameEventListener;

/** Detached real native chunk and listener registries supplied to the history fixture. */
final class PearlListenerFixture {
    static Map<Long, LevelChunk> chunks(boolean withListener) throws ReflectiveOperationException {
        return chunks(withListener ? 0 : Integer.MIN_VALUE);
    }

    static Map<Long, LevelChunk> chunks(int listenerX) throws ReflectiveOperationException {
        boolean oldest = Nexus.VERSION.equals("1.18.2");
        Field position = ChunkAccess.class.getDeclaredField("chunkPos");
        position.setAccessible(true);
        Field events = LevelChunk.class.getDeclaredField(oldest ? "gameEventDispatcherSections" : "gameEventListenerRegistrySections");
        events.setAccessible(true);
        Map<Long, LevelChunk> chunks = new HashMap<>();
        for (int x = -2; x <= 5; x++) for (int z = -2; z <= 2; z++) {
            ChunkPos chunkPos = new ChunkPos(x, z);
            LevelChunk chunk = NativeProjectileTest.allocate(LevelChunk.class);
            position.set(chunk, chunkPos);
            Int2ObjectOpenHashMap<Object> sections = new Int2ObjectOpenHashMap<>();
            if (x == listenerX && z == 0) {
                String registryName = "net.minecraft.world.level.gameevent.EuclideanGameEvent"
                        + (oldest ? "Dispatcher" : "ListenerRegistry");
                Class<?> registry = Class.forName(registryName);
                Object instance = NativeProjectileTest.allocate(registry);
                Field listeners = registry.getDeclaredField("listeners");
                listeners.setAccessible(true);
                GameEventListener listener = (GameEventListener) Proxy.newProxyInstance(GameEventListener.class.getClassLoader(),
                        new Class<?>[]{GameEventListener.class}, (proxy, method, args) -> {
                            throw new AssertionError("A registered native listener was invoked during preflight: " + method.getName());
                        });
                listeners.set(instance, new ArrayList<>(List.of(listener)));
                sections.put(4, instance);
            }
            events.set(chunk, sections);
            chunks.put(chunkPos.toLong(), chunk);
        }
        return chunks;
    }
}
