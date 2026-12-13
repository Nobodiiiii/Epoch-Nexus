package com.nobodiiiii.nexus;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;

final class NativeConduit {
    private static final String TARGET = "Target", FORGE_DATA = "ForgeData";
    private static final Field LIVE = field("destroyTarget", "f_59189_");
    private static final Field UNRESOLVED = field("destroyTargetUUID", "f_59190_");

    private NativeConduit() {}

    static void capture(ConduitBlockEntity conduit, CompoundTag payload) {
        // Vanilla saves the live entity but omits the UUID until it resolves.
        if (!payload.contains(TARGET)) {
            UUID unresolved = (UUID) get(UNRESOLVED, conduit);
            if (unresolved != null) payload.putUUID(TARGET, unresolved);
        }
        if (payload.contains(FORGE_DATA, Tag.TAG_COMPOUND) && payload.getCompound(FORGE_DATA).isEmpty())
            payload.remove(FORGE_DATA);
    }

    static void read(ConduitBlockEntity conduit, CompoundTag payload) throws IOException {
        CompoundTag nativeTag = payload.copy();
        if (nativeTag.contains(TARGET) && !nativeTag.hasUUID(TARGET)
                || nativeTag.contains(FORGE_DATA) && !nativeTag.contains(FORGE_DATA, Tag.TAG_COMPOUND))
            throw new IOException("Invalid portable conduit target");
        CompoundTag loadTag = nativeTag.copy();
        if (!loadTag.contains(FORGE_DATA) && conduit.saveWithFullMetadata().contains(FORGE_DATA))
            loadTag.put(FORGE_DATA, new CompoundTag());
        try {
            LIVE.set(conduit, null);
            UNRESOLVED.set(conduit, null);
        } catch (IllegalAccessException error) {
            throw new IOException("Cannot reset the native conduit target", error);
        }
        conduit.load(loadTag);
        CompoundTag actual = conduit.saveWithFullMetadata();
        capture(conduit, actual);
        if (!Objects.equals(nativeTag.get(TARGET), actual.get(TARGET))
                || !Objects.equals(nativeTag.get(FORGE_DATA), actual.get(FORGE_DATA))
                || !Nexus.preservesNbt(nativeTag, actual))
            throw new IOException("Native conduit changed its target or payload");
    }

    private static Object get(Field field, ConduitBlockEntity conduit) {
        try {
            return field.get(conduit);
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Cannot read the native conduit target", error);
        }
    }

    private static Field field(String mapped, String srg) {
        for (String name : new String[]{mapped, srg}) try {
            Field field = ConduitBlockEntity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException ignored) { }
        throw new IllegalStateException("Cannot resolve native conduit field " + mapped);
    }
}
