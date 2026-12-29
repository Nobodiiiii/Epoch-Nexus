package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;

/** Adapt the native renderer's visibility list and section upload queue. */
abstract class SectionAccess {
    static int entries(ViewArea area) {
        var entries = area.chunks;
        return entries == null ? 0 : entries.length;
    }
    static ChunkRenderDispatcher dispatcher(LevelRenderer renderer) { return renderer.getChunkRenderDispatcher(); }
    // These renderers have no separate sentinel for a region compiled as air.
    static boolean compiledAsAir(ChunkRenderDispatcher.CompiledChunk compiled) { return false; }
    static void rebuildLanding(ChunkRenderDispatcher dispatcher, ChunkRenderDispatcher.RenderChunk mesh) {
        dispatcher.rebuildChunkSync(mesh, new net.minecraft.client.renderer.chunk.RenderRegionCache());
        mesh.setNotDirty();
    }
    // The synthetic info only wraps this grid slot. Native graph nodes are
    // never cached here, and a moving slot supplies its current origin.
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, Object> entries = new IdentityHashMap<>();
    static void clearVisibleEntries() { entries.clear(); }
    static boolean hasVisibleAccess() { return Native.INFO != null && Native.CHUNK != null; }
    static ChunkRenderDispatcher.RenderChunk visibleMesh(Object info) {
        try { return (ChunkRenderDispatcher.RenderChunk) Native.CHUNK.invokeExact(info); }
        catch (Throwable failure) { throw new IllegalStateException(failure); }
    }
    static Object visibleEntry(ChunkRenderDispatcher.RenderChunk section) throws ReflectiveOperationException {
        var info = entries.get(section);
        if (info == null) {
            info = Native.INFO.newInstance(section, null, 0);
            entries.put(section, info);
        }
        return info;
    }
    static BlockPos origin(Object info) {
        return visibleMesh(info).getOrigin();
    }

    private static Field optionalField(Class<?> owner, String srg) {
        if (owner == null) return null;
        try { return ObfuscationReflectionHelper.findField(owner, srg); }
        catch (RuntimeException | LinkageError unavailable) {
            NativeField.warn("section visibility " + owner.getSimpleName() + "." + srg, unavailable);
            return null;
        }
    }

    private static Method optionalMethod(Class<?> owner, String srg, Class<?>... params) {
        try { return ObfuscationReflectionHelper.findMethod(owner, srg, params); }
        catch (RuntimeException | LinkageError unavailable) {
            NativeField.warn("section visibility " + owner.getSimpleName() + "." + srg, unavailable);
            return null;
        }
    }

    static final class Grid {
        static final Field AREA = optionalField(LevelRenderer.class, "f_109469_");
    }

    static final class Native {
        static final Field VISIBLE = optionalField(LevelRenderer.class, "f_194297_");
        static final Field UPLOAD = optionalField(ChunkRenderDispatcher.class, "f_112675_");
        static final Method AT = optionalMethod(ViewArea.class, "m_110866_", BlockPos.class);
        static final Constructor<?> INFO = constructor();
        static final MethodHandle CHUNK = chunk();

        private static MethodHandle chunk() {
            var field = optionalField(INFO == null ? null : INFO.getDeclaringClass(), "f_109839_");
            if (field == null) return null;
            try {
                return MethodHandles.lookup().unreflectGetter(field)
                    .asType(MethodType.methodType(ChunkRenderDispatcher.RenderChunk.class, Object.class));
            } catch (IllegalAccessException unavailable) {
                NativeField.warn("section visibility RenderChunkInfo.chunk", unavailable);
                return null;
            }
        }

        private static Constructor<?> constructor() {
            try {
                var info = Class.forName(LevelRenderer.class.getName() + "$RenderChunkInfo");
                var constructor = info.getDeclaredConstructor(ChunkRenderDispatcher.RenderChunk.class, Direction.class, int.class);
                constructor.setAccessible(true);
                return constructor;
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                NativeField.warn("section visibility RenderChunkInfo", unavailable);
                return null;
            }
        }
    }
}
