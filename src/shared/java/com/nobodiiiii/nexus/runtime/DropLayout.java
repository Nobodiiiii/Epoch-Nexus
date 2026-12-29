package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/** The manifest and the live mount check the same reservation, under their
 * existing commit lock. No layout check acquires a ledger or a second mount. */
public record DropLayout(UUID zone, long epoch, long revision, ZoneBounds bounds) {
    static final long MAX_BYTES = 8L << 20;

    static boolean owns(ZoneBounds bounds, boolean guest, Point p) {
        return guest == (bounds.isBlockBox() ? bounds.contains(p.x(), p.y(), p.z()) : bounds.owns(p.x(), p.z()));
    }

    public void check(JsonObject job, ZoneBounds next) throws IOException {
        if (job == null) return;
        if (!zone.toString().equals(job.get("zone").getAsString()) || epoch != job.get("epoch").getAsLong())
            throw new IOException("掉落物交接归属已改变");
        // Evacuation is sealed for the future revision before its layout commits.
        if (job.get("layout").getAsLong() > revision) return;
        for (var row : job.getAsJsonArray("drops")) {
            var at = Point.read(row.getAsJsonObject(), "");
            if (owns(bounds, true, at) != owns(next, true, at))
                throw new IOException("等待本格掉落物到达");
        }
    }

    public void checkStored(Path directory, ZoneBounds next) throws IOException {
        check(disk(directory.resolve("guest-drops.json")), next);
        check(disk(directory.resolve("main-drops.json")), next);
    }

    static JsonObject disk(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES)
                throw new IOException("掉落物交接记录无效");
            return AtomicFiles.readObject(path);
        } catch (IOException race) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
            throw race;
        }
    }
}
