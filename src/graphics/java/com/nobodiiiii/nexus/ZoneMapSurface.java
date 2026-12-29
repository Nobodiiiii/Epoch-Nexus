package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneBounds.RegionRelation;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

/** A read-only map for one open screen. Both native palettes are sampled on their own client threads. */
final class ZoneMapSurface implements AutoCloseable {
    private static final int SIDE = ZonePanelState.GRID_SIZE, WIDTH = SIDE * 16;
    private static final int STRIP = 3, SAMPLES = STRIP * 256, STRIPS = SIDE * SIDE / STRIP;
    private static final int COLOR_BYTES = SAMPLES * 5;

    /** Unknown (0) and known empty (1) are distinct. Height only resolves overlap, never shading. */
    abstract static class Column {
        static final int UNKNOWN = -2, CLEAR = -1;
        final int floor;
        Column(int floor) { this.floor = floor; }
        abstract int top(int x, int z);
        abstract int color(int x, int y, int z);

        long sample(int x, int z, ZoneBounds mixed, boolean guest) {
            for (int y = top(x,z); y >= floor; y--) {
                if (mixed != null && mixed.ownsBlock(x,y,z) != guest) continue;
                int rgb = color(x,y,z);
                if (rgb == UNKNOWN) return 0;
                if (rgb != CLEAR) return ((long)(y - Short.MIN_VALUE) << 24) | (rgb & 0xffffff);
            }
            return 1;
        }
    }

    /** One in-flight request per viewer. A stale or lost strip cannot hold up frame presentation. */
    static final class Exchange {
        final AtomicReference<JsonObject> incoming = new AtomicReference<>(), outgoing = new AtomicReference<>();
        volatile boolean supported;

        void receive(JsonObject data) {
            // Parse on the authenticated control link. No malformed header can reach the native client tick.
            data.get("epoch").getAsBigDecimal().longValueExact();
            data.get("revision").getAsBigDecimal().longValueExact();
            data.get("id").getAsBigDecimal().longValueExact();
            data.get("x").getAsBigDecimal().intValueExact();
            data.get("z").getAsBigDecimal().intValueExact();
            if (data.has("colors") && data.get("colors").getAsString().length() != COLOR_BYTES / 3 * 4) return;
            incoming.set(data);
        }

        void clear() {
            supported = false;
            incoming.set(null);
            outgoing.set(null);
        }
    }

    private static boolean needs(RegionRelation relation, boolean guest) {
        return relation == RegionRelation.MIXED || (relation == RegionRelation.INSIDE) == guest;
    }

    private static long[] sample(ZoneBounds bounds, boolean guest, int cx, int cz) {
        long[] result = new long[SAMPLES];
        for (int i = 0; i < STRIP; i++) {
            int x = cx + i, from = i * 256;
            if (x < -ChunkKey.LIMIT || x >= ChunkKey.LIMIT || cz < -ChunkKey.LIMIT || cz >= ChunkKey.LIMIT) continue;
            var relation = bounds == null ? RegionRelation.OUTSIDE : bounds.classifyColumn(x,cz);
            if (!needs(relation,guest)) {
                Arrays.fill(result,from,from + 256,1L);
                continue;
            }
            try {
                var column = ZoneRenderSession.platform().mapColumn(x,cz);
                if (column == null) continue;
                ZoneBounds mixed = relation == RegionRelation.MIXED ? bounds : null;
                for (int p = 0; p < 256; p++)
                    result[from+p] = column.sample(x*16 + (p & 15),cz*16 + (p >> 4),mixed,guest);
            } catch (RuntimeException failure) {
                // A mod-provided map color may require context unavailable on a client.
                ZoneRenderSession.diagnostic("zoneMapSampleError", failure.toString());
            }
        }
        return result;
    }

    /** A request is only a view of chunks the other client has already received. */
    static void serve() {
        var sync = ZoneRenderSession.frames();
        if (sync == null || !sync.map.supported || sync.map.incoming.get() == null) return;
        var config = sync.config();
        if (config == null || sync.ownsAuthority(config)) return;
        var r = sync.map.incoming.getAndSet(null);
        var session = ZoneLocalSession.state();
        if (r == null || r.has("colors") || session == null || !sync.readyFor(session.current())
                || !matches(r,config)) return;
        int x = r.get("x").getAsInt(), z = r.get("z").getAsInt();
        if (x < -ChunkKey.LIMIT - STRIP || x >= ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z >= ChunkKey.LIMIT) return;
        var strip = sample(config.bounds(),session.isRemote(),x,z);
        var bytes = ByteBuffer.allocate(COLOR_BYTES);
        for (long pixel : strip) bytes.put((byte)(pixel >>> 32)).putInt((int)pixel);
        if (config != sync.config()) return;
        var reply = request(r.get("id").getAsLong(),config,x,z);
        reply.addProperty("colors", Base64.getEncoder().encodeToString(bytes.array()));
        sync.map.outgoing.set(reply);
        sync.signal();
    }

    private static JsonObject request(long id, ZoneFrameSync.Config c, int x, int z) {
        return AtomicFiles.objectOf("id",id,"x",x,"z",z,"epoch",c.epoch(),"revision",c.layoutRevision());
    }

    private static boolean matches(JsonObject data, ZoneFrameSync.Config c) {
        return data.get("epoch").getAsLong() == c.epoch() && data.get("revision").getAsLong() == c.layoutRevision();
    }

    private static long sequence;
    private long pending;
    private int centerX, centerZ, cursor, wait;
    private ZoneSessionState source;
    private ZoneBounds layout;
    private ZoneFrameSync connection;
    private long epoch, region, revision;
    private int[] image;
    private final int[] pixels = new int[WIDTH * WIDTH];
    private final boolean[] missed = new boolean[STRIPS];

    int[] pixels() { return image; }

    void tick(int cx, int cz) {
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        var guest = session != null && session.isRemote();
        if ((guest && current == null) || !ZoneLocalSession.ownsNativePlayer()) {
            close();
            return;
        }
        var sync = ZoneRenderSession.frames();
        // During sleep the coordinator still has authoritative geometry, but no foreign pixels.
        var host = ZoneLocalSession.main();
        var box = host == null ? null : host.box();
        var bounds = current != null ? current.bounds() : box == null ? null : box.bounds();
        long nextEpoch = current == null ? -1 : current.epoch();
        long nextRegion = current != null ? current.regionRevision() : box == null ? -1 : box.geometryRevision();
        long nextRevision = current != null ? current.layoutRevision() : box == null ? -1 : box.layoutRevision();
        if (sync == null || !sync.map.supported || !sync.readyFor(current)) sync = null;
        // A strip belongs to one exact layout and link. The rest of the map belongs
        // to the viewport and player session, not to a transient frame negotiation.
        if (cx != centerX || cz != centerZ || source != session || epoch != nextEpoch || region != nextRegion) {
            close();
            centerX = cx;
            centerZ = cz;
            source = session;
            epoch = nextEpoch;
            region = nextRegion;
        } else if (layout != bounds && layout != null && bounds != null) {
            invalidateCells(layout.cells(),bounds.cells());
        }
        layout = bounds;
        if (pending != 0 && (connection != sync || revision != nextRevision)) {
            // An invalidated request must not keep the scan stuck on the same strip.
            pending = 0;
            paint(guest,null);
        }
        connection = sync;
        revision = nextRevision;
        var config = sync == null ? null : sync.config();
        if (config != null && (config.epoch() != epoch || config.layoutRevision() != revision || !sync.ownsAuthority(config))) return;
        if (pending != 0 && config != null) {
            var result = sync.map.incoming.getAndSet(null);
            if (result != null && result.has("colors") && result.get("id").getAsLong() == pending
                    && result.get("x").getAsInt() == startX() && result.get("z").getAsInt() == startZ()
                    && matches(result,config)) {
                byte[] bytes;
                try { bytes = Base64.getDecoder().decode(result.get("colors").getAsString()); }
                catch (IllegalArgumentException malformed) { bytes = null; }
                paint(guest, bytes != null && bytes.length == COLOR_BYTES ? ByteBuffer.wrap(bytes) : null);
                pending = 0;
            }
            if (pending != 0 && ++wait < 5) return;
            if (pending != 0) paint(guest,null);
            pending = 0;
        }
        // Visit the central strip first, then interleave rows across the viewport.
        int x = startX(), z = startZ();
        if (config != null) {
            for (int i = 0; i < STRIP; i++) {
                if (!needs(layout.classifyColumn(x+i,z),!guest)) continue;
                wait = 0;
                pending = ++sequence;
                sync.map.outgoing.set(request(pending,config,x,z));
                sync.signal();
                return;
            }
        }
        paint(guest,null);
    }

    // Within a region revision only cell ownership can change. Invalidate the
    // affected X/Z samples, including edits anywhere above or below the surface.
    private void invalidateCells(ZoneCells before, ZoneCells after) {
        if (image == null || before == after) return;
        var delta = before.xorIfFits(after);
        boolean changed = delta == null ? erase(before) | erase(after) : erase(delta);
        if (changed) image = pixels.clone();
    }

    private boolean erase(ZoneCells cells) {
        boolean changed = false;
        for (var section : cells.sections()) {
            int x = section.x() - centerX + SIDE/2, z = section.z() - centerZ + SIDE/2;
            if (x < 0 || x >= SIDE || z < 0 || z >= SIDE) continue;
            int origin = z * 16 * WIDTH + x * 16;
            var mask = cells.mask(section);
            for (int p = mask.nextSetBit(0); p >= 0; p = mask.nextSetBit(p+1)) {
                int at = origin + (p & 15) + ((p >> 4) & 15) * WIDTH;
                changed |= pixels[at] != 0;
                pixels[at] = 0;
            }
        }
        return changed;
    }

    private int index() { return (STRIPS / 2 + 10 * cursor) % STRIPS; }

    private int startX() { return centerX - SIDE/2 + (index() * STRIP) % SIDE; }
    private int startZ() { return centerZ - SIDE/2 + index() * STRIP / SIDE; }

    private void paint(boolean guest, ByteBuffer peer) {
        int x = startX(), z = startZ();
        long[] local = sample(layout,guest,x,z);
        boolean changed = false, missingReply = false;
        for (int i = 0; i < STRIP; i++) {
            var relation = layout == null ? RegionRelation.OUTSIDE : layout.classifyColumn(x+i,z);
            boolean remote = needs(relation,!guest);
            // One missed reply is not evidence of an empty column. Give the next
            // pass a chance to refresh it. Explicit unloaded/clear samples still apply.
            if (remote && peer == null) {
                missingReply = true;
                if (!missed[cursor]) continue;
            }
            int origin = (z - centerZ + SIDE/2) * 16 * WIDTH + (x+i - centerX + SIDE/2) * 16;
            for (int p = 0; p < 256; p++) {
                long a = local[i*256+p];
                long b = peer == null ? 0 : (peer.get() & 255L) << 32 | (peer.getInt() & 0xffffffffL);
                if (!remote) b = 1;
                long top = a == 0 || b == 0 ? 0 : Math.max(a,b);
                int color = top <= 1 ? 0 : 0xff000000 | (int)top;
                int at = origin + (p & 15) + (p >> 4) * WIDTH;
                if (pixels[at] != color) {
                    pixels[at] = color;
                    changed = true;
                }
            }
        }
        missed[cursor] = missingReply;
        cursor = (cursor + 1) % STRIPS;
        if (changed) image = pixels.clone();
    }

    @Override public void close() {
        source = null;
        layout = null;
        connection = null;
        pending = 0;
        cursor = 0;
        image = null;
        Arrays.fill(missed,false);
        Arrays.fill(pixels,0);
    }
}
