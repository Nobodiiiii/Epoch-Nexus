package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.DragonFireballState;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.DragonFireball;
import net.minecraft.world.entity.projectile.LargeFireball;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.SmallFireball;
import net.minecraft.world.entity.projectile.WitherSkull;

/** Keeps a carried fireball inert until its exact native owner has mounted. */
public final class NativeDragonFireball {
    private static final String FLIGHT_ARCHIVE = "NexusDragonFireballFlight";
    private static final String WITHER_SKULL = "minecraft:wither_skull";
    static final String NATIVE_SKULL_MODE = "NexusWitherSkullMode";
    private static final ReferenceQueue<Projectile> COLLECTED = new ReferenceQueue<>();
    private static final Set<ProjectileReference> UNVERIFIED_SKULLS = new HashSet<>();

    private NativeDragonFireball() {}

    static void capture(WorldObjects.Actor actor, Entity entity, CompoundTag nativeTag) {
        if (!tracked(entity)) return;
        CompoundTag state = new CompoundTag();
        CompoundTag forge = nativeTag.getCompound("ForgeData");
        boolean stripMode = witherSkull(entity) && forge.contains(NATIVE_SKULL_MODE);
        if (stripMode) {
            forge.remove(NATIVE_SKULL_MODE);
            shareForgeData(actor, nativeTag, forge);
        }
        if (witherSkull(entity)) {
            WitherSkull skull = (WitherSkull) entity;
            if (!skullModeKnown(skull)) return;
            state.putBoolean("Dangerous", skull.isDangerous());
        }
        state.putBoolean("OwnerKnown", true);
        if (nativeTag.hasUUID("Owner")) state.putString("Owner", nativeTag.getUUID("Owner").toString());
        state.putBoolean("LeftOwner", nativeTag.getBoolean("LeftOwner"));
        state.putBoolean("HasBeenShot", nativeTag.getBoolean("HasBeenShot"));
        if (entity instanceof LargeFireball large) {
            int power = ExplosionStrength.read(large);
            if (power != nativeTag.getByte("ExplosionPower")) state.putInt("ExplosionPower", power);
        }
        if (forge.contains(FLIGHT_ARCHIVE)) {
            CompoundTag archive = forge.getCompound(FLIGHT_ARCHIVE);
            if (entity.getStringUUID().equals(archive.getString("UUID"))) {
                if (archive.contains("Life", Tag.TAG_INT)) state.putInt("Life", archive.getInt("Life"));
                if (archive.contains("TicksInAir", Tag.TAG_INT) && archive.getInt("TicksInAir") >= 0)
                    state.putInt("TicksInAir", archive.getInt("TicksInAir"));
            }
            forge.remove(FLIGHT_ARCHIVE);
            shareForgeData(actor, nativeTag, forge);
        }
        actor.fireballState = state.toString();
    }

    private static void shareForgeData(WorldObjects.Actor actor, CompoundTag nativeTag, CompoundTag forge) {
        if (forge.isEmpty()) nativeTag.remove("ForgeData");
        actor.payload = nativeTag.toString();
    }

    static void verifyInput(ActorNbt view, CompoundTag nativeTag) throws IOException {
        if (WITHER_SKULL.equals(nativeTag.getString("id")) && view.fireballState == null)
            throw new IOException("Native Wither skull has no verified dangerous state");
        if (view.fireballState != null || DragonFireballState.ID.equals(nativeTag.getString("id"))) validate(nativeTag);
    }

    static void install(ActorNbt view, Entity entity, CompoundTag expected, CompoundTag observed) throws Exception {
        if (view.fireballState == null && !DragonFireballState.ID.equals(expected.getString("id"))) return;
        if (!tracked(entity) || !expected.getString("id").equals(observed.getString("id")))
            throw new IOException("Native fireball identity differs");
        validate(observed);
        AbstractHurtingProjectile fireball = (AbstractHurtingProjectile) entity;
        ListTag power = expected.getList("power", Tag.TAG_DOUBLE);
        if (!power.equals(observed.get("power"))
                || Double.compare(fireball.xPower, power.getDouble(0)) != 0
                || Double.compare(fireball.yPower, power.getDouble(1)) != 0
                || Double.compare(fireball.zPower, power.getDouble(2)) != 0
                || !Objects.equals(expected.get("Owner"), observed.get("Owner"))
                || expected.getBoolean("LeftOwner") != observed.getBoolean("LeftOwner")
                || expected.getBoolean("HasBeenShot") != observed.getBoolean("HasBeenShot"))
            throw new IOException("Native fireball changed its acceleration or launch state");
        if (view.fireballState != null) {
            CompoundTag state = TagParser.parseTag(view.fireballState);
            if (witherSkull(fireball)) installSkullMode((WitherSkull) fireball, state);
            CompoundTag archive = new CompoundTag();
            if (state.contains("Life", Tag.TAG_INT)) archive.putInt("Life", state.getInt("Life"));
            if (state.contains("TicksInAir", Tag.TAG_INT)) archive.putInt("TicksInAir", state.getInt("TicksInAir"));
            if (!archive.isEmpty()) {
                archive.putString("UUID", fireball.getStringUUID());
                fireball.getPersistentData().put(FLIGHT_ARCHIVE, archive);
                observed.put("ForgeData", fireball.getPersistentData().copy());
            }
            if (witherSkull(fireball)) writeNativeSkull((WitherSkull) fireball, observed);
        }
    }

    private static void installSkullMode(WitherSkull skull, CompoundTag state) throws IOException {
        if (!state.contains("Dangerous", Tag.TAG_BYTE)) throw new IOException("Missing typed Wither skull dangerous state");
        verifyFlag(state, "Dangerous");
        boolean dangerous = state.getBoolean("Dangerous");
        skull.setDangerous(dangerous);
        if (skull.isDangerous() != dangerous) throw new IOException("Native Wither skull changed dangerous state");
        setSkullModeKnown(skull, true);
    }

    /** Stock WitherSkull NBT omits its synced dangerous flag. Store it only in native world data. */
    public static void writeNativeSkull(WitherSkull skull, CompoundTag nativeTag) {
        if (!witherSkull(skull)) return;
        CompoundTag forge = nativeTag.getCompound("ForgeData");
        if (skullModeKnown(skull)) {
            CompoundTag mode = new CompoundTag();
            mode.putUUID("UUID", skull.getUUID());
            mode.putBoolean("Dangerous", skull.isDangerous());
            forge.put(NATIVE_SKULL_MODE, mode);
        } else forge.remove(NATIVE_SKULL_MODE);
        if (forge.isEmpty()) nativeTag.remove("ForgeData");
        else nativeTag.put("ForgeData", forge);
    }

    /** Invoked after the native entity UUID and projectile owner fields have loaded. */
    public static void readNativeSkull(WitherSkull skull, CompoundTag nativeTag) {
        if (!witherSkull(skull)) return;
        setSkullModeKnown(skull, false);
        CompoundTag mode = nativeTag.getCompound("ForgeData").getCompound(NATIVE_SKULL_MODE);
        if (!mode.hasUUID("UUID") || !skull.getUUID().equals(mode.getUUID("UUID"))) return;
        try {
            installSkullMode(skull, mode);
        } catch (IOException invalid) {
            // Unwitnessed raw actors stay dormant instead of inheriting the constructor's false.
        }
    }

    private static void validate(CompoundTag nativeTag) throws IOException {
        ListTag power = nativeTag.getList("power", Tag.TAG_DOUBLE);
        if (power.size() != 3 || !Double.isFinite(power.getDouble(0)) || !Double.isFinite(power.getDouble(1))
                || !Double.isFinite(power.getDouble(2))) throw new IOException("Invalid native dragon fireball acceleration");
        if (nativeTag.contains("Owner") && !nativeTag.hasUUID("Owner")) throw new IOException("Invalid native dragon fireball owner");
        verifyFlag(nativeTag, "LeftOwner");
        verifyFlag(nativeTag, "HasBeenShot");
    }

    private static void verifyFlag(CompoundTag nativeTag, String key) throws IOException {
        if (nativeTag.contains(key) && (!nativeTag.contains(key, Tag.TAG_BYTE)
                || nativeTag.getByte(key) < 0 || nativeTag.getByte(key) > 1))
            throw new IOException("Invalid native dragon fireball " + key);
    }

    private static final class ExplosionStrength {
        private static final Field POWER = findPower();

        private static Field findPower() {
            for (String name : new String[]{"explosionPower", "f_37197_"}) {
                try {
                    Field field = LargeFireball.class.getDeclaredField(name);
                    if (field.getType() != int.class) continue;
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) { }
            }
            throw new IllegalStateException("Missing native large fireball explosion strength");
        }

        static int read(LargeFireball fireball) {
            try { return POWER.getInt(fireball); }
            catch (IllegalAccessException error) { throw new IllegalStateException("Cannot read native fireball strength", error); }
        }
    }

    private static boolean tracked(Entity entity) {
        return entity.getClass() == DragonFireball.class && entity.getType() == EntityType.DRAGON_FIREBALL
                || ordinary(entity);
    }

    private static boolean ordinary(Entity entity) {
        return entity.getClass() == LargeFireball.class && entity.getType() == EntityType.FIREBALL
                || entity.getClass() == SmallFireball.class && entity.getType() == EntityType.SMALL_FIREBALL
                || witherSkull(entity);
    }

    private static boolean witherSkull(Entity entity) {
        return entity.getClass() == WitherSkull.class && entity.getType() == EntityType.WITHER_SKULL;
    }

    private static final class ProjectileReference extends WeakReference<Projectile> {
        private final int identity;

        ProjectileReference(Projectile projectile, ReferenceQueue<Projectile> queue) {
            super(projectile, queue);
            identity = System.identityHashCode(projectile);
        }

        @Override public int hashCode() { return identity; }
        @Override public boolean equals(Object other) {
            Projectile projectile = get();
            return this == other || projectile != null && other instanceof ProjectileReference reference && projectile == reference.get();
        }
    }

    private static synchronized boolean skullModeKnown(WitherSkull skull) {
        retireCollected();
        return !UNVERIFIED_SKULLS.contains(new ProjectileReference(skull, null));
    }

    private static synchronized void setSkullModeKnown(WitherSkull skull, boolean known) {
        retireCollected();
        if (known) UNVERIFIED_SKULLS.remove(new ProjectileReference(skull, null));
        else {
            UNVERIFIED_SKULLS.add(new ProjectileReference(skull, COLLECTED));
        }
    }

    private static void retireCollected() {
        for (ProjectileReference collected; (collected = (ProjectileReference) COLLECTED.poll()) != null;) {
            UNVERIFIED_SKULLS.remove(collected);
        }
    }
}
