package com.nobodiiiii.nexus;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;

import java.lang.reflect.Field;

/** Clears both vanilla server digging cursors when the player changes authority. */
final class ZoneNativeMining {
    private static final class Fields {
        static final Class<ServerPlayerGameMode> OWNER = ServerPlayerGameMode.class;
        static final Field ACTIVE = field(OWNER, "isDestroyingBlock", "f_9249_");
        static final Field ACTIVE_POS = field(OWNER, "destroyPos", "f_9251_");
        static final Field DELAYED = field(OWNER, "hasDelayedDestroy", "f_9253_");
        static final Field DELAYED_POS = field(OWNER, "delayedDestroyPos", "f_9254_");
        static final Field STAGE = field(OWNER, "lastSentState", "f_9256_");
    }

    // The server mode computes its own crack stage on every native tick.
    // A cancelled or externally replaced target has no live cursor.
    static int stage(ServerPlayer player, BlockPos position) {
        var mode = player.gameMode;
        return flag(Fields.ACTIVE, mode) && position.equals(read(Fields.ACTIVE_POS, mode))
            ? (int)read(Fields.STAGE, mode) : -1;
    }

    static void clear(ServerLevel level, ServerPlayer player) {
        clear(level, player, Fields.ACTIVE, Fields.ACTIVE_POS);
        clear(level, player, Fields.DELAYED, Fields.DELAYED_POS);
    }

    private static void clear(ServerLevel level, ServerPlayer player, Field flag, Field cell) {
        var mode = player.gameMode;
        if (!flag(flag, mode)) return;
        write(flag, mode, false);
        write(Fields.STAGE, mode, -1);
        level.destroyBlockProgress(player.getId(), (BlockPos) read(cell, mode), -1);
    }

    static Field field(Class<?> owner, String development, String srg) {
        try {
            Field field = owner.getDeclaredField(development);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException production) {
            return ModernPlatform.mappedField(owner, srg);
        }
    }

    static Object read(Field field, Object owner) {
        try { return field.get(owner); }
        catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    static void write(Field field, Object owner, Object value) {
        try { field.set(owner, value); }
        catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    private static boolean flag(Field field, Object owner) { return (boolean) read(field, owner); }

    private ZoneNativeMining() {}
}
