package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.EndGatewayPayloads;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;

/** Preserves the gateway's current exit and the remaining loaded ticks of its native cooldown. */
public final class NativeEndGateway {
    private static final String AGE = "Age", EXIT = "ExitPortal", EXACT = "ExactTeleport";
    private static final String COOLDOWN = EndGatewayPayloads.COOLDOWN;
    private static final Set<String> EXIT_FIELDS = Set.of("X", "Y", "Z");
    private static final Field LIVE_COOLDOWN = cooldownField();

    private NativeEndGateway() {}

    static void capture(BlockEntity entity, CompoundTag payload) {
        if (entity.getClass() != TheEndGatewayBlockEntity.class || LIVE_COOLDOWN == null) return;
        try {
            int cooldown = LIVE_COOLDOWN.getInt(entity);
            if (cooldown == 0) payload.remove(COOLDOWN);
            else payload.putInt(COOLDOWN, cooldown);
        } catch (IllegalAccessException inaccessible) {
            // Vanilla disk fields remain intact when the runtime field cannot be read.
        }
    }

    static void read(BlockEntity entity, CompoundTag payload) throws IOException {
        if (entity.getClass() != TheEndGatewayBlockEntity.class || !entity.getBlockState().is(Blocks.END_GATEWAY)
                || !EndGatewayPayloads.ID.equals(payload.getString("id")))
            throw new IOException("Unexpected native end gateway identity");
        if (payload.contains(AGE) && !payload.contains(AGE, Tag.TAG_LONG)) throw new IOException("Invalid end gateway age");
        if (payload.contains(EXACT) && (!payload.contains(EXACT, Tag.TAG_BYTE)
                || payload.getByte(EXACT) != 0 && payload.getByte(EXACT) != 1))
            throw new IOException("Invalid end gateway exact teleport flag");
        if (payload.contains(EXIT)) verifyExit(payload);
        int cooldown = payload.getInt(COOLDOWN);
        if (payload.contains(COOLDOWN) && (!payload.contains(COOLDOWN, Tag.TAG_INT)
                || cooldown < 1 || cooldown > EndGatewayPayloads.MAX_COOLDOWN))
            throw new IOException("Invalid end gateway cooldown");

        TheEndGatewayBlockEntity tile = (TheEndGatewayBlockEntity) entity;
        CompoundTag nativeTag = payload.copy();
        nativeTag.remove(COOLDOWN);
        if (nativeTag.contains(EXACT) && !nativeTag.getBoolean(EXACT)) nativeTag.remove(EXACT);
        if (nativeTag.contains("keepPacked", Tag.TAG_BYTE) && nativeTag.getByte("keepPacked") == 0)
            nativeTag.remove("keepPacked");
        // Vanilla only assigns an exit when its field exists, so clear any previous exit before reading.
        tile.setExitPosition(null, false);
        tile.load(nativeTag);
        CompoundTag observed = tile.saveWithFullMetadata();
        if (!Nexus.preservesNbt(nativeTag, observed) || nativeTag.contains(EXIT) != observed.contains(EXIT))
            throw new IOException("Native end gateway load changed the saved exit or metadata");
        restoreCooldown(tile, cooldown);
    }

    private static void verifyExit(CompoundTag payload) throws IOException {
        CompoundTag exit = payload.getCompound(EXIT);
        if (!exit.getAllKeys().equals(EXIT_FIELDS) || !exit.contains("X", Tag.TAG_INT)
                || !exit.contains("Y", Tag.TAG_INT) || !exit.contains("Z", Tag.TAG_INT)
                || !Level.isInSpawnableBounds(NbtUtils.readBlockPos(exit)))
            throw new IOException("Invalid native end gateway exit position");
    }

    private static void restoreCooldown(TheEndGatewayBlockEntity tile, int cooldown) throws IOException {
        if (LIVE_COOLDOWN == null) {
            if (cooldown != 0 || tile.isCoolingDown()) throw new IOException("Native end gateway cooldown field is unavailable");
            return;
        }
        try {
            LIVE_COOLDOWN.setInt(tile, cooldown);
            if (LIVE_COOLDOWN.getInt(tile) != cooldown || tile.isCoolingDown() != (cooldown > 0))
                throw new IOException("Native end gateway cooldown did not roundtrip");
        } catch (IllegalAccessException inaccessible) {
            throw new IOException("Cannot restore native end gateway cooldown", inaccessible);
        }
    }

    private static Field cooldownField() {
        for (String name : new String[]{"teleportCooldown", "f_59927_"}) try {
            Field field = TheEndGatewayBlockEntity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException unavailable) { }
        return null;
    }
}
