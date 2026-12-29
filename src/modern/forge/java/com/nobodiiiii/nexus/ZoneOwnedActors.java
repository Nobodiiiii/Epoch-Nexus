package com.nobodiiiii.nexus;

import net.minecraft.client.renderer.MultiBufferSource;
import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/** Only translucent actors need a separate color accumulation. Opaque draws keep their native buffers. */
final class ZoneOwnedActors implements AutoCloseable {
    private final Map<RenderType, Boolean> sheets = new WeakHashMap<>();
    private final Deferred translucent = new Deferred();

    MultiBufferSource source(MultiBufferSource original) {
        return type -> {
            if (!sheets.computeIfAbsent(type, ZoneOwnedActors::isSheet)) return original.getBuffer(type);
            var sink = translucent.buffer(type);
            return sink == null ? original.getBuffer(type) : sink;
        };
    }

    private static boolean isSheet(RenderType type) {
        // The sheet resolve expects the native premultiplied blend and a depth write.
        try {
            if (type.mode() != com.mojang.blaze3d.vertex.VertexFormat.Mode.QUADS
                    || !type.getClass().getName().equals(RenderType.class.getName() + "$CompositeRenderType")) return false;
            Object state = field(type.getClass(), "state", "f_110511_").get(type);
            return matches(state, "transparencyState", "f_110577_", "TRANSLUCENT_TRANSPARENCY", "f_110139_")
                && matches(state, "outputState", "f_110587_", "MAIN_TARGET", "f_110123_")
                && matches(state, "writeMaskState", "f_110589_", "COLOR_DEPTH_WRITE", "f_110114_")
                && matches(state, "depthTestState", "f_110581_", "LEQUAL_DEPTH_TEST", "f_110113_");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) { return false; }
    }

    private static boolean matches(Object state, String member, String mapped, String constant, String srg)
            throws ReflectiveOperationException {
        return field(state.getClass(), member, mapped).get(state) == field(RenderStateShard.class, constant, srg).get(null);
    }

    private static Field field(Class<?> owner, String name, String srg) throws ReflectiveOperationException {
        Field result;
        try { result = owner.getDeclaredField(name); }
        catch (NoSuchFieldException obfuscated) { result = owner.getDeclaredField(srg); }
        result.setAccessible(true);
        return result;
    }

    int pending() { return translucent.fixed.size(); }
    void flush() { translucent.finish(); }

    void discard() { translucent.discard(); }

    @Override public void close() {
        translucent.close();
        sheets.clear();
    }

    private static final class Deferred implements AutoCloseable {
        private final Map<RenderType, BufferBuilder> fixed = new LinkedHashMap<>();
        // The Forge BufferBuilder uses native allocations with no close method.
        // Reuse only empty builders on the render thread, never world or texture keys.
        private static final ArrayDeque<BufferBuilder> IDLE = new ArrayDeque<>();
        private static final BufferBuilder FALLBACK = new BufferBuilder(256);
        private MultiBufferSource.BufferSource batches;

        com.mojang.blaze3d.vertex.VertexConsumer buffer(RenderType type) {
            if (!fixed.containsKey(type)) {
                if (fixed.size() >= 128) return null;
                BufferBuilder builder = IDLE.pollFirst();
                fixed.put(type, builder == null ? new BufferBuilder(Math.min(type.bufferSize(), 1024)) : builder);
            }
            // Non-fixed types may flush during getBuffer when the next texture arrives.
            if (batches == null) batches = MultiBufferSource.immediateWithBuffers(fixed, FALLBACK);
            return batches.getBuffer(type);
        }

        void finish() {
            if (fixed.isEmpty()) return;
            ZoneParticleDraw.captureBatches(batches::endBatch);
            IDLE.addAll(fixed.values());
            fixed.clear();
        }

        void discard() {
            // Never contribute queued geometry to a different camera after an aborted frame.
            if (!fixed.isEmpty()) {
                batches = null;
                for (var builder : fixed.values()) {
                    if (builder.building()) ForgeBindings.finishDiscard(builder);
                    builder.discard();
                    builder.unsetDefaultColor();
                    IDLE.addLast(builder);
                }
                fixed.clear();
            }
        }

        @Override public void close() {
            discard();
            batches = null;
        }
    }
}
