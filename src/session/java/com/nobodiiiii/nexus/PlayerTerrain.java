package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.TerrainSection;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import java.util.function.Predicate;

/** Immutable movement pages. Only the server requests sections and refreshes
 * the snapshot. The client cannot subscribe or touch the terrain LRU. */
final class PlayerTerrain {
    private final ZoneSessionState session;
    final long epoch, layout;
    private final int cx, cy, cz;
    private final TerrainSection[] pages;

    private PlayerTerrain(ZoneSessionState session, long epoch, long layout, int cx, int cy, int cz, TerrainSection[] pages) {
        this.session = session;
        this.epoch = epoch;
        this.layout = layout;
        this.cx = cx;
        this.cy = cy;
        this.cz = cz;
        this.pages = pages;
    }

    static PlayerTerrain capture(TerrainView view, ZoneSessionState session, long epoch, int x, int y, int z,
                                 Predicate<Section> foreground) {
        int cx = x >> 4, cy = y >> 4, cz = z >> 4;
        var pages = new TerrainSection[27];
        int i = 0;
        boolean any = false;
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            var key = new Section(cx + dx, cy + dy, cz + dz);
            var page = view.movementSection(key, foreground.test(key));
            pages[i++] = page;
            any |= page != null;
        }
        return any ? new PlayerTerrain(session, epoch, view.layout(), cx, cy, cz, pages) : null;
    }

    PlayerTerrain refresh(TerrainView view) {
        var next = new TerrainSection[27];
        int i = 0;
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
            next[i++] = view.movementSnapshot(new Section(cx + dx, cy + dy, cz + dz));
        return new PlayerTerrain(session, epoch, view.layout(), cx, cy, cz, next);
    }

    /** A write can affect faces across section edges. Preserve the pinned
     * layout and copy the array only if an existing page is affected. */
    PlayerTerrain changed(TerrainView view, int x, int y, int z) {
        TerrainSection[] next = null;
        for (int sy = (y - 1) >> 4; sy <= (y + 1) >> 4; sy++)
            for (int sz = (z - 1) >> 4; sz <= (z + 1) >> 4; sz++)
                for (int sx = (x - 1) >> 4; sx <= (x + 1) >> 4; sx++) {
                    int i = index(sx, sy, sz);
                    if (i < 0 || pages[i] == null) continue;
                    if (next == null) next = pages.clone();
                    next[i] = view.movementSnapshot(pages[i].address());
                }
        return next == null ? this : new PlayerTerrain(session, epoch, layout, cx, cy, cz, next);
    }

    private int index(int sx, int sy, int sz) {
        int dx = sx - cx, dy = sy - cy, dz = sz - cz;
        if (Math.abs(dx) > 1 || Math.abs(dy) > 1 || Math.abs(dz) > 1) return -1;
        return ((dy + 1) * 3 + dz + 1) * 3 + dx + 1;
    }

    TerrainSection page(int x, int y, int z) {
        int i = index(x >> 4, y >> 4, z >> 4);
        return i < 0 ? null : pages[i];
    }

    boolean authorized() {
        // The control stream carries the player epoch but can lag a committed cell edit.
        var current = session.current();
        return current != null && current.bounds().isBlockBox() && current.epoch() == epoch && session.ownsAuthority(current);
    }
}
