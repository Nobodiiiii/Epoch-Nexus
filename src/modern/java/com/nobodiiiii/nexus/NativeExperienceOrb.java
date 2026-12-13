package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.lang.reflect.Field;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;

/** Native experience orbs keep a denomination and a count, with stock pickup timing on the player. */
final class NativeExperienceOrb {
    static final String ID = "minecraft:experience_orb";
    private static final Field HEALTH = field("health", "f_20769_");
    private static final Field AGE = field("age", "f_20767_");

    private NativeExperienceOrb() {}

    static boolean applies(WorldObjects.Actor actor) {
        return ID.equals(WorldObjects.canonicalType(actor.type, actor.version));
    }

    static boolean stock(Entity entity) {
        return entity.getClass() == ExperienceOrb.class && entity.getType() == EntityType.EXPERIENCE_ORB;
    }

    static void capture(WorldObjects.Actor actor, Entity entity, CompoundTag nativeTag) throws IOException {
        if (!stock(entity)) return;
        actor.experienceState = state((ExperienceOrb) entity, nativeTag).toString();
    }

    static void verify(ActorNbt view, Entity entity, CompoundTag observed) throws Exception {
        if (!stock(entity) || view.experienceState == null) throw new IOException("Expected an exact native experience orb");
        CompoundTag wanted = TagParser.parseTag(view.experienceState);
        if (wanted.contains("PickupDelay")) {
            if (!wanted.contains("PickupDelay", Tag.TAG_INT) || wanted.getInt("PickupDelay") != 0)
                throw new IOException("Modern experience orbs cannot retain an individual pickup delay");
            wanted.remove("PickupDelay");
        }
        ExperienceOrb orb = (ExperienceOrb) entity;
        if (wanted.getAllKeys().size() != 4 || !wanted.contains("Count", Tag.TAG_INT)
                || !observed.contains("Count", Tag.TAG_INT) || wanted.getInt("Count") < 1
                || wanted.getInt("Count") != observed.getInt("Count"))
            throw new IOException("Native experience orb changed its grouping");
        for (String key : new String[] {"Health", "Age", "Value"}) {
            if (!wanted.contains(key, Tag.TAG_INT) || !observed.contains(key, Tag.TAG_SHORT)
                    || (short) wanted.getInt(key) != observed.getShort(key))
                throw new IOException("Native experience orb changed its " + key);
        }
        write(HEALTH, orb, wanted.getInt("Health"));
        write(AGE, orb, wanted.getInt("Age"));
        orb.value = wanted.getInt("Value");
        if (!wanted.equals(state(orb, observed))) throw new IOException("Native experience orb did not retain the restored lifetime");
    }

    private static CompoundTag state(ExperienceOrb orb, CompoundTag nativeTag) throws IOException {
        CompoundTag runtime = new CompoundTag();
        captureShort(runtime, nativeTag, "Health", read(HEALTH, orb));
        captureShort(runtime, nativeTag, "Age", read(AGE, orb));
        captureShort(runtime, nativeTag, "Value", orb.getValue());
        if (!nativeTag.contains("Count", Tag.TAG_INT) || nativeTag.getInt("Count") < 1)
            throw new IOException("Invalid native experience orb count");
        runtime.putInt("Count", nativeTag.getInt("Count"));
        return runtime;
    }

    private static void captureShort(CompoundTag runtime, CompoundTag raw, String key, int actual) throws IOException {
        if (!raw.contains(key, Tag.TAG_SHORT) || (short) actual != raw.getShort(key))
            throw new IOException("Invalid native experience orb " + key);
        runtime.putInt(key, actual);
    }

    static boolean sameState(Entity first, Entity second) {
        if (!stock(first) || !stock(second)) return true;
        ExperienceOrb before = (ExperienceOrb) first;
        ExperienceOrb after = (ExperienceOrb) second;
        return before.getValue() == after.getValue() && read(HEALTH, before) == read(HEALTH, after) && read(AGE, before) == read(AGE, after);
    }

    private static Field field(String mapped, String srg) {
        for (String name : new String[] {mapped, srg}) try {
            Field field = ExperienceOrb.class.getDeclaredField(name);
            if (field.getType() != int.class) continue;
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException ignored) { }
        throw new IllegalStateException("Missing native experience orb " + mapped);
    }

    private static int read(Field field, ExperienceOrb orb) {
        try { return field.getInt(orb); }
        catch (IllegalAccessException error) { throw new IllegalStateException("Cannot read native orb state", error); }
    }

    private static void write(Field field, ExperienceOrb orb, int value) {
        try { field.setInt(orb, value); }
        catch (IllegalAccessException error) { throw new IllegalStateException("Cannot restore native orb state", error); }
    }
}
