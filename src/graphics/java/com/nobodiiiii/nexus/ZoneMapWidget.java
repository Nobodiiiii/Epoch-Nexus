package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZonePanelState;

import static com.nobodiiiii.nexus.PanelCanvas.*;

/** Local view over a fixed 9x9 surface snapshot. Map gestures only affect selection. */
final class ZoneMapWidget {
    private ZoneMapSurface surface;
    ChunkKey center, here, selected, end;
    int facing, count = ZonePanelState.GRID_SIZE;
    private int anchorX, anchorY;
    private ChunkKey pan, sampled;
    private boolean selecting;

    record Grid(int x, int y, int step, int count, ChunkKey center) {
        int size() { return count * step; }

        ChunkKey key(int col, int row) {
            if (center == null || col < 0 || row < 0 || col >= count || row >= count) return null;
            int inset = ZonePanelState.RADIUS - count/2;
            return ZonePanelState.cell(center, col + inset, row + inset);
        }

        ChunkKey at(int mx, int my) {
            return key(Math.floorDiv(mx - x, step), Math.floorDiv(my - y, step));
        }
    }

    boolean position(int x, int z, float yaw) {
        int direction = Math.floorMod(Math.round(yaw / 90f), 4);
        if (here != null && here.x == x && here.z == z && facing == direction) return false;
        here = new ChunkKey(x, z);
        facing = direction;
        if (center == null) recenter();
        return true;
    }

    void tick() {
        if (center == null) return;
        if (surface == null) surface = new ZoneMapSurface();
        surface.tick(center.x, center.z);
        sampled = center;
    }

    void close() {
        if (surface != null) surface.close();
        surface = null;
        release();
    }

    void recenter() {
        center = selected = here;
        count = ZonePanelState.GRID_SIZE;
        end = null;
        release();
    }

    boolean selectedVisible() {
        return selected != null && center != null && Math.abs(selected.x - center.x) <= count/2
            && Math.abs(selected.z - center.z) <= count/2;
    }

    void select(ChunkKey key) {
        selected = key;
        end = null;
    }

    boolean range() { return end != null && !end.equals(selected); }
    String dimensions() { return (Math.abs(selected.x - end.x)+1) + " × " + (Math.abs(selected.z - end.z)+1); }

    boolean includes(ChunkKey key) {
        if (selected == null || key == null) return false;
        if (!range()) return key.equals(selected);
        return key.x >= Math.min(selected.x,end.x) && key.x <= Math.max(selected.x,end.x)
            && key.z >= Math.min(selected.z,end.z) && key.z <= Math.max(selected.z,end.z);
    }

    private static int clamp(int n) { return Math.max(-ChunkKey.LIMIT, Math.min(ChunkKey.LIMIT - 1, n)); }

    boolean zoom(Grid g, int x, int y, double delta) {
        if (g == null || delta == 0) return false;
        var target = g.at(x, y);
        if (target == null) return false;
        int next = Math.max(3, Math.min(ZonePanelState.GRID_SIZE, count + (delta > 0 ? -2 : 2)));
        if (next == count) return true;
        int dx = (x - g.x)*next/g.size() - next/2;
        int dz = (y - g.y)*next/g.size() - next/2;
        center = new ChunkKey(clamp(target.x - dx), clamp(target.z - dz));
        count = next;
        release();
        return true;
    }

    boolean press(Grid g, int x, int y, int button) {
        release();
        if (g == null || g.at(x,y) == null) return false;
        if (button == 0) selecting = true;
        if (button == 1) {
            pan = g.center;
            anchorX = x;
            anchorY = y;
        }
        return pan != null;
    }

    boolean drag(Grid g, int x, int y) {
        if (g == null) return false;
        if (pan != null) {
            center = new ChunkKey(clamp(pan.x - (x-anchorX)/g.step), clamp(pan.z - (y-anchorY)/g.step));
            return true;
        }
        if (selecting && selected != null) {
            var key = g.at(x,y);
            if (key != null) end = key;
            return true;
        }
        return false;
    }

    void release() { pan = null; selecting = false; }

    String arrow() { return switch (facing) { case 0 -> "↓"; case 1 -> "←"; case 2 -> "↑"; default -> "→"; }; }

    void draw(PanelCanvas c, Grid g, ZonePanelState state, ChunkKey hover) {
        int side = g.size(), step = g.step;
        int[] pixels = surface == null || !g.center.equals(sampled) ? null : surface.pixels();
        if (pixels != null) c.map(pixels, g.x, g.y, side, g.count);
        for (int i = 0; i <= g.count; i++) {
            c.fill(g.x + step*i, g.y, g.x + step*i + 1, g.y + side, 0x940c0917);
            c.fill(g.x, g.y + step*i, g.x + side, g.y + step*i + 1, 0x940c0917);
        }
        var box = state.view().box();
        for (int row = 0; row < g.count; row++) for (int col = 0; col < g.count; col++) {
            var at = g.key(col,row);
            if (at == null) continue;
            int x = g.x + step*col, y = g.y + step*row;
            if (state.whole(at)) {
                c.fill(x + 1, y + 1, x + step, y + step, 0x925f219c);
                outline(c, x, y, step, LILAC);
                if (box != null && !box.bounds().solidColumnAt(at.x, at.z))
                    c.fill(x + 2, y + 2, x + 5, y + 5, GOLD);
            } else if (state.partial(at)) {
                var bounds = box.bounds();
                if (bounds.terrain().ownsColumn(at.x,at.z)) {
                    c.fill(x + 1, y + 1, x + step, y + step, 0x7827a5ce);
                    for (int d = 1; d < step - 1; d += 3)
                        c.fill(x + d, y + step - d, x + d + 1, y + step - d + 1, 0xff87ecff);
                } else c.fill(x + 2, y + 2, x + 5, y + 5, GOLD);
            }
            if (at.equals(hover)) c.fill(x + 1, y + 1, x + step, y + step, 0x55ffffff);
            if (includes(at)) {
                if (range()) c.fill(x + 1, y + 1, x + step, y + step, 0x45faf6de);
                outline(c, x, y, step, WHITE);
            }
            if (at.equals(here)) c.text(arrow(), x + step/2, y + (step-9)/2, step + 2, GOLD);
        }
    }

    private static void outline(PanelCanvas c, int x, int y, int size, int color) {
        c.fill(x, y, x + size, y + 1, color);
        c.fill(x, y + size, x + size + 1, y + size + 1, color);
        c.fill(x, y, x + 1, y + size, color);
        c.fill(x + size, y, x + size + 1, y + size, color);
    }
}
