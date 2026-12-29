package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.EnderPearlPayload;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.UUID;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;

/** Checks newly mounted pearls before native owner-dependent flight and portal dispatch. */
public final class NativeEnderPearl {
    static final String ID = EnderPearlPayload.ID;
    private static final Field FORGE_DATA = field(Entity.class, "persistentData", "persistentData", CompoundTag.class);
    private static final Field OWNER = field(Projectile.class, "ownerUUID", "f_37244_", UUID.class);
    private static final String PORTAL = "PearlPortal";
    private static final ClassValue<Boolean> ORDINARY_OWNER = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return type.getName().startsWith("net.minecraft.world.entity.")
                    && inherited(type, "teleportTo", "m_6021_", double.class, double.class, double.class)
                    && inherited(type, "moveTo", "m_7678_", double.class, double.class, double.class, float.class, float.class)
                    && inherited(type, "resetFallDistance", "m_183634_");
        }
    };

    private NativeEnderPearl() {}

    static boolean stock(Entity entity) {
        return entity.getClass() == ThrownEnderpearl.class && entity.getType() == EntityType.ENDER_PEARL;
    }

    static void capturePortal(ThrownEnderpearl pearl, CompoundTag state) {
        var portal = pearl.portalProcess;
        if (portal != null && !portal.hasExpired()) state.putBoolean(PORTAL, true);
    }

    static void restorePortal(ThrownEnderpearl pearl, CompoundTag state) throws IOException {
        if (state.contains(PORTAL)) throw new IOException("An active portal belongs to its native world");
    }

    static boolean samePortalState(Entity live, Entity projected) {
        if (!stock(live) || !stock(projected)) return true;
        CompoundTag before = new CompoundTag(), after = new CompoundTag();
        capturePortal((ThrownEnderpearl) live, before);
        capturePortal((ThrownEnderpearl) projected, after);
        return before.equals(after);
    }

    static void captureOwnerKind(ThrownEnderpearl pearl, CompoundTag state) {
        if (!(pearl.getCommandSenderWorld() instanceof ServerLevel world)) return;
        if (playerOwner(pearl, world) != null) state.putString(EnderPearlPayload.OWNER_KIND, "player");
        else if (ordinaryOwner(pearl, world) != null) state.putString(EnderPearlPayload.OWNER_KIND, "actor");
    }

    private static ServerPlayer playerOwner(ThrownEnderpearl pearl, ServerLevel world) {
        UUID id = (UUID) read(OWNER, pearl);
        Entity owner = id == null ? null : world.getEntity(id);
        if (!(owner instanceof ServerPlayer player) || owner.getClass() != ServerPlayer.class || player.isRemoved()
                || !player.isAlive() || !id.equals(player.getUUID()) || player.getCommandSenderWorld() != world
                || player.isPassenger() || player.isVehicle() || player.isSleeping() || !player.getShoulderEntityLeft().isEmpty()
                || !player.getShoulderEntityRight().isEmpty() || !NativePearlPlayerPlatform.connected(player))
            return null;
        return player;
    }

    static LivingEntity ordinaryOwner(ThrownEnderpearl pearl, ServerLevel world) {
        UUID id = (UUID) read(OWNER, pearl);
        Entity owner = id == null ? null : world.getEntity(id);
        if (!(owner instanceof LivingEntity living) || owner instanceof Player || !living.isAlive()
                || owner.isRemoved() || !id.equals(owner.getUUID()) || owner.getCommandSenderWorld() != world
                || owner.isPassenger() || owner.isVehicle() || owner instanceof Mob mob && mob.isLeashed()
                || !"minecraft".equals(EntityType.getKey(owner.getType()).getNamespace()) || !ORDINARY_OWNER.get(owner.getClass()))
            return null;
        return living;
    }

    static boolean transferPresent(ThrownEnderpearl pearl) {
        CompoundTag data = (CompoundTag) read(FORGE_DATA, pearl);
        return data != null && data.contains(EnderPearlPayload.TRANSFER);
    }

    private static boolean inherited(Class<?> type, String mapped, String srg, Class<?>... parameters) {
        for (String name : new String[] {mapped, srg}) try {
            return type.getMethod(name, parameters).getDeclaringClass() == Entity.class;
        } catch (NoSuchMethodException ignored) { }
        return false;
    }

    private static Field field(Class<?> owner, String mapped, String srg, Class<?> type) {
        for (String name : new String[] {mapped, srg}) try {
            Field field = owner.getDeclaredField(name);
            if (field.getType() != type) continue;
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException ignored) { }
        throw new IllegalStateException("Missing native projectile field " + mapped);
    }

    private static Object read(Field field, Entity pearl) {
        try { return field.get(pearl); }
        catch (IllegalAccessException error) { throw new IllegalStateException("Cannot read native pearl " + field.getName(), error); }
    }

    private static void write(Field field, Entity pearl, Object value) {
        try { field.set(pearl, value); }
        catch (IllegalAccessException error) { throw new IllegalStateException("Cannot restore native pearl " + field.getName(), error); }
    }
}
