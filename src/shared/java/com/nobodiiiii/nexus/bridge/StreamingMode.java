package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Protocol identifier and native terrain hook checks. */
public final class StreamingMode {
    public static final int PROTOCOL = 6;
    private StreamingMode() {}
    public static void requireProjectionOwner(Path world) {
        ZoneMountSpec admitted = WorldAccess.zoneProjection();
        if (Files.exists(world.resolve("nexus").resolve(ZoneProtocol.PROJECTION_MARKER), LinkOption.NOFOLLOW_LINKS)
            && (admitted == null || !admitted.save.equals(world.toAbsolutePath().normalize())))
            throw new IllegalStateException("时区投影只能由宿主协调器打开");
    }
}
