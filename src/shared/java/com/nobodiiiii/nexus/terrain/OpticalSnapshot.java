package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable, atomically published optical directory for lock-free concurrent readers
 * (server thread, light worker thread, client thread, and chunk mesh builders).
 * Two-level 32x32 chunk region arrays avoid boxing and per-section hash overhead.
 */
public final class OpticalSnapshot {
    public static final int MIN_SECTION = ZoneBounds.MIN_BOX_Y >> 4;
    public static final int MAX_SECTION = ZoneBounds.MAX_BOX_Y >> 4;
    public static final int SECTIONS = MAX_SECTION - MIN_SECTION;
    private static final int REGION_SIZE = 32;
    private static final int REGION_MASK = REGION_SIZE - 1;
    private static final int REGION_CELLS = REGION_SIZE * REGION_SIZE;

    public static final OpticalSnapshot EMPTY = new OpticalSnapshot(0, 0, null, false, new long[0], new Region[0]);

    public static final class Column {
        private final OpticalPage[] pages;
        private final UUID space;
        private final int lightMask;
        private final int emitterMask;
        private final int nonEmptyMask;
        private volatile short[] skyHeights;

        Column(OpticalPage[] pages, UUID space) {
            this.pages = pages;
            this.space = space;
            int light = 0, emit = 0, nonEmpty = 0;
            for (int i = 0; i < SECTIONS; i++) {
                var page = pages[i];
                if (page == null) continue;
                int bit = 1 << i;
                if (!page.isEmpty()) nonEmpty |= bit;
                if (page.hasLight()) light |= bit;
                if (page.hasEmitters()) emit |= bit;
            }
            this.lightMask = light;
            this.emitterMask = emit;
            this.nonEmptyMask = nonEmpty;
        }

        public UUID space() { return space; }
        public boolean hasAnyLight() { return lightMask != 0; }
        public boolean hasAnyEmitters() { return emitterMask != 0; }
        public boolean hasLight(int sy) {
            int idx = sy - MIN_SECTION;
            return idx >= 0 && idx < SECTIONS && (lightMask & (1 << idx)) != 0;
        }
        public boolean hasEmitters(int sy) {
            int idx = sy - MIN_SECTION;
            return idx >= 0 && idx < SECTIONS && (emitterMask & (1 << idx)) != 0;
        }
        public int highestLightSection() {
            return lightMask == 0 ? Integer.MIN_VALUE : MIN_SECTION + (31 - Integer.numberOfLeadingZeros(lightMask));
        }
        /** Highest (y + 1) of any foreign cell with opacity > 0 in [minY, maxY), or Integer.MIN_VALUE if none. */
        public int foreignSkyHeight(int lx, int lz, int minY, int maxY) {
            if (lightMask == 0) return Integer.MIN_VALUE;
            int minS = Math.max(MIN_SECTION, minY >> 4);
            int maxS = Math.min(MAX_SECTION - 1, (maxY - 1) >> 4);
            if (minS == 0 && maxS == 15) {
                short[] table = skyHeights;
                if (table == null) {
                    table = new short[256];
                    int topS = Math.min(15, highestLightSection());
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            int found = 0;
                            outer:
                            for (int sy = topS; sy >= 0; sy--) {
                                OpticalPage p = pages[sy - MIN_SECTION];
                                if (p == null || !p.hasLight()) continue;
                                int baseY = sy << 4;
                                for (int ly = 15; ly >= 0; ly--) {
                                    OpticalCell c = p.get(ZoneSpatialIndex.local(x, ly, z));
                                    if (!c.isUnavailable() && c.opacity() > 0) {
                                        found = baseY + ly + 1;
                                        break outer;
                                    }
                                }
                            }
                            table[(z << 4) | x] = (short) found;
                        }
                    }
                    skyHeights = table;
                }
                int h = table[(lz << 4) | lx];
                return h == 0 ? Integer.MIN_VALUE : h;
            }
            int topS = Math.min(maxS, highestLightSection());
            for (int sy = topS; sy >= minS; sy--) {
                OpticalPage p = pages[sy - MIN_SECTION];
                if (p == null || !p.hasLight()) continue;
                int baseY = sy << 4;
                for (int ly = 15; ly >= 0; ly--) {
                    int y = baseY + ly;
                    if (y < minY || y >= maxY) continue;
                    OpticalCell c = p.get(ZoneSpatialIndex.local(lx, ly, lz));
                    if (!c.isUnavailable() && c.opacity() > 0) return y + 1;
                }
            }
            return Integer.MIN_VALUE;
        }
        public OpticalPage page(int sy) {
            int idx = sy - MIN_SECTION;
            return idx >= 0 && idx < SECTIONS ? pages[idx] : null;
        }
        boolean isEmptyColumn() {
            for (int i = 0; i < SECTIONS; i++) if (pages[i] != null) return false;
            return true;
        }
    }

    private static final class Region {
        final Column[] columns;
        int occupied;
        Region(Column[] columns, int occupied) {
            this.columns = columns;
            this.occupied = occupied;
        }
    }

    private final long revision;
    private final long layout;
    private final ZoneBounds bounds;
    private final boolean special;
    private final long[] regionKeys;
    private final Region[] regions;

    private OpticalSnapshot(long revision, long layout, ZoneBounds bounds, boolean special,
                            long[] regionKeys, Region[] regions) {
        this.revision = revision;
        this.layout = layout;
        this.bounds = bounds;
        this.special = special;
        this.regionKeys = regionKeys;
        this.regions = regions;
    }

    public long revision() { return revision; }
    public long layout() { return layout; }
    public ZoneBounds bounds() { return bounds; }
    public boolean special() { return special; }
    public boolean active() { return bounds != null && regionKeys.length != 0; }

    public boolean isForeign(int x, int y, int z) {
        if (bounds == null || y < ZoneBounds.MIN_BOX_Y || y >= ZoneBounds.MAX_BOX_Y) return false;
        return bounds.ownsBlock(x, y, z) != special;
    }

    private static long regionKey(int cx, int cz) {
        return (((long)(cx >> 5)) << 32) | ((cz >> 5) & 0xFFFFFFFFL);
    }

    private static int slot(int cx, int cz) {
        return (cx & REGION_MASK) | ((cz & REGION_MASK) << 5);
    }

    private Region findRegion(long key) {
        int n = regionKeys.length;
        if (n == 0) return null;
        if (n <= 8) {
            for (int i = 0; i < n; i++) if (regionKeys[i] == key) return regions[i];
            return null;
        }
        int idx = Arrays.binarySearch(regionKeys, key);
        return idx >= 0 ? regions[idx] : null;
    }

    public Column column(int cx, int cz) {
        var region = findRegion(regionKey(cx, cz));
        return region == null ? null : region.columns[slot(cx, cz)];
    }

    public Column column(int cx, int cz, UUID expectedSpace) {
        var col = column(cx, cz);
        return col != null && Objects.equals(col.space, expectedSpace) ? col : null;
    }

    public OpticalPage page(int sx, int sy, int sz, UUID expectedSpace) {
        var col = column(sx, sz, expectedSpace);
        return col == null ? null : col.page(sy);
    }

    /**
     * Ownership-verified cell lookup. Returns null when local, out of range, mismatched
     * space, not yet received, or explicitly unavailable. Returns OpticalCell.AIR for
     * verified foreign empty cells so callers distinguish verified transparency from missing data.
     */
    public OpticalCell cell(int x, int y, int z, UUID expectedSpace) {
        if (bounds == null || y < ZoneBounds.MIN_BOX_Y || y >= ZoneBounds.MAX_BOX_Y) return null;
        var col = column(x >> 4, z >> 4, expectedSpace);
        if (col == null) return null;
        if (expectedSpace == null && bounds.ownsBlock(x, y, z) == special) return null;
        var page = col.page(y >> 4);
        if (page == null || page.isUnavailable()) return null;
        var cell = page.get(ZoneSpatialIndex.local(x, y, z));
        return cell.isUnavailable() ? null : cell;
    }

    public boolean sectionHasLight(int sx, int sy, int sz, UUID expectedSpace) {
        var col = column(sx, sz, expectedSpace);
        return col != null && col.hasLight(sy);
    }

    public int highestLightSection(int cx, int cz, UUID expectedSpace) {
        var col = column(cx, cz, expectedSpace);
        return col == null ? Integer.MIN_VALUE : col.highestLightSection();
    }

    Editor edit(long nextRevision, ZoneBounds nextBounds, long nextLayout, boolean nextSpecial) {
        return new Editor(this, nextRevision, nextBounds, nextLayout, nextSpecial);
    }

    static final class Editor {
        private final long revision;
        private final ZoneBounds bounds;
        private final long layout;
        private final boolean special;
        private final Map<Long, Region> regions = new HashMap<>();
        private final Map<Long, OpticalPage[]> dirtyColumns = new HashMap<>();
        private final Map<Long, UUID> dirtySpaces = new HashMap<>();

        Editor(OpticalSnapshot base, long revision, ZoneBounds bounds, long layout, boolean special) {
            this.revision = revision;
            this.bounds = bounds;
            this.layout = layout;
            this.special = special;
            for (int i = 0; i < base.regionKeys.length; i++) regions.put(base.regionKeys[i], base.regions[i]);
        }

        private static long columnKey(int cx, int cz) {
            return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        }

        void put(int sx, int sy, int sz, UUID space, OpticalPage page) {
            int idx = sy - MIN_SECTION;
            if (idx < 0 || idx >= SECTIONS) return;
            long ck = columnKey(sx, sz);
            var pages = dirtyColumns.get(ck);
            if (pages == null) {
                var r = regions.get(regionKey(sx, sz));
                var existing = r == null ? null : r.columns[slot(sx, sz)];
                if (existing != null && Objects.equals(existing.space, space)) {
                    pages = existing.pages.clone();
                } else {
                    pages = new OpticalPage[SECTIONS];
                }
                dirtyColumns.put(ck, pages);
                dirtySpaces.put(ck, space);
            } else if (!Objects.equals(dirtySpaces.get(ck), space)) {
                Arrays.fill(pages, null);
                dirtySpaces.put(ck, space);
            }
            pages[idx] = page;
        }

        void remove(int sx, int sy, int sz) {
            int idx = sy - MIN_SECTION;
            if (idx < 0 || idx >= SECTIONS) return;
            long ck = columnKey(sx, sz);
            var pages = dirtyColumns.get(ck);
            if (pages == null) {
                var r = regions.get(regionKey(sx, sz));
                var existing = r == null ? null : r.columns[slot(sx, sz)];
                if (existing == null || existing.pages[idx] == null) return;
                pages = existing.pages.clone();
                dirtyColumns.put(ck, pages);
                dirtySpaces.put(ck, existing.space);
            }
            pages[idx] = null;
        }

        void clearAll() {
            regions.clear();
            dirtyColumns.clear();
            dirtySpaces.clear();
        }

        OpticalSnapshot build() {
            if (!dirtyColumns.isEmpty()) {
                var clonedRegions = new HashMap<Long, Region>();
                for (var entry : dirtyColumns.entrySet()) {
                    long ck = entry.getKey();
                    int cx = (int)(ck >> 32);
                    int cz = (int) ck;
                    long rk = regionKey(cx, cz);
                    var region = clonedRegions.get(rk);
                    if (region == null) {
                        var existing = regions.get(rk);
                        region = existing == null ? new Region(new Column[REGION_CELLS], 0)
                            : new Region(existing.columns.clone(), existing.occupied);
                        clonedRegions.put(rk, region);
                    }
                    int s = slot(cx, cz);
                    var prev = region.columns[s];
                    var nextCol = new Column(entry.getValue(), dirtySpaces.get(ck));
                    if (nextCol.isEmptyColumn()) {
                        if (prev != null) {
                            region.columns[s] = null;
                            region.occupied--;
                        }
                    } else {
                        if (prev == null) region.occupied++;
                        region.columns[s] = nextCol;
                    }
                }
                for (var entry : clonedRegions.entrySet()) {
                    if (entry.getValue().occupied == 0) regions.remove(entry.getKey());
                    else regions.put(entry.getKey(), entry.getValue());
                }
            }
            int n = regions.size();
            if (n == 0) return new OpticalSnapshot(revision, layout, bounds, special, new long[0], new Region[0]);
            long[] keys = new long[n];
            int i = 0;
            for (var k : regions.keySet()) keys[i++] = k;
            Arrays.sort(keys);
            var vals = new Region[n];
            for (i = 0; i < n; i++) vals[i] = regions.get(keys[i]);
            return new OpticalSnapshot(revision, layout, bounds, special, keys, vals);
        }
    }
}
