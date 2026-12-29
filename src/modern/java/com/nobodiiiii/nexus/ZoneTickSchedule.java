package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.server.MinecraftServer;

/** Reset the native tick budget after the zone input fence releases the server thread. */
final class ZoneTickSchedule {
    private static final String SCHEDULER = "zone tick deadlines";
    private static final java.lang.reflect.Field NEXT = NativeField.find(SCHEDULER,
        MinecraftServer.class, "nextTickTime" + ModernPlatform.DEADLINE_SUFFIX, "f_129726_");
    private static final java.lang.reflect.Field DELAYED = NativeField.find(SCHEDULER,
        MinecraftServer.class, "delayedTasksMaxNextTickTime" + ModernPlatform.DEADLINE_SUFFIX, "f_129727_");

    private ZoneTickSchedule() {}

    static void reset(MinecraftServer server) {
        if (NEXT == null || DELAYED == null) return;
        long now = ModernPlatform.tickClock();
        try {
            NEXT.setLong(server, now);
            DELAYED.setLong(server, now);
        } catch (IllegalAccessException | RuntimeException error) {
            NativeField.warn(SCHEDULER, error);
        }
    }
}
