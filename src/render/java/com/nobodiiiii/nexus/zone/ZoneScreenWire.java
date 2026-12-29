package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

/** A screen generation shares the final texture lane with ordinary camera frames. */
public final class ZoneScreenWire {
    private static final int FRAME_BITS = 24;
    private static final long FRAME_MASK = (1L << FRAME_BITS) - 1;
    private static final long SCREEN_BASE = 1L << 56;
    private static final int HUD_BASE = 1 << 29;

    public enum Kind { MOVE, BUTTON, SCROLL, KEY, CHARACTER, BLUR, CLOSE, USE_RELEASE }

    public record Event(long epoch, int revision, long sequence, Kind kind, double x, double y,
                        double scroll, int code, int scan, int action, int modifiers) {
        public Event {
            if (epoch < 1 || revision < 1 || sequence < 1 || !(x >= 0 && x <= 1) || !(y >= 0 && y <= 1)
                || !(Math.abs(scroll) <= 100) || code < -1 || code > Character.MAX_CODE_POINT
                || scan < 0 || action < 0 || action > 2 || (modifiers & ~63) != 0)
                throw new IllegalArgumentException("Invalid remote screen event");
        }

        public JsonObject json() {
            return AtomicFiles.objectOf("epoch", epoch, "revision", revision, "seq", sequence, "kind", kind.name(), "x", x, "y", y,
                "scroll", scroll, "code", code, "scan", scan, "action", action, "mods", modifiers);
        }

        public static Event read(JsonObject data) {
            return new Event(integer(data, "epoch"), Math.toIntExact(integer(data, "revision")), integer(data, "seq"),
                Kind.valueOf(data.get("kind").getAsString()), data.get("x").getAsDouble(), data.get("y").getAsDouble(),
                data.get("scroll").getAsDouble(), Math.toIntExact(integer(data, "code")), Math.toIntExact(integer(data, "scan")),
                Math.toIntExact(integer(data, "action")), Math.toIntExact(integer(data, "mods")));
        }
    }

    public static JsonObject state(ZonePlayGate.Screen binding, long geometry, boolean open) {
        var state = AtomicFiles.objectOf("epoch", binding.id().epoch(), "geometry", geometry, "revision", binding.revision(),
            "menu", binding.menu(), "open", open);
        if (binding.id().interaction() != null) state.addProperty("interaction", binding.id().interaction().toString());
        return state;
    }

    public static JsonObject input(ZonePlayGate.Screen binding, long geometry, Event event) {
        if (event.epoch() != binding.id().epoch() || event.revision() != binding.revision())
            throw new IllegalArgumentException("Stale remote screen input");
        var data = event.json();
        data.addProperty("interaction", binding.id().interaction().toString());
        data.addProperty("menu", binding.menu());
        data.addProperty("geometry", geometry);
        return data;
    }

    public static final class Cursor {
        private long through;

        public void reset() { through = 0; }

        public boolean accept(Event event, long epoch, int revision) {
            if (event.epoch != epoch || event.revision != revision || event.sequence <= through) return false;
            through = event.sequence;
            return true;
        }
    }

    /** Both renderers observe the same approved press. Keep its hints below
     * the hotbar range without a render handshake on the input connection. */
    public static int useHud(long press) {
        return press == 0 ? 0 : HUD_BASE | ((int)press & (HUD_BASE - 1));
    }

    public static boolean isUseHud(int revision) {
        return revision >= HUD_BASE && revision < 2 * HUD_BASE;
    }

    public static long sample(int revision, long frame) {
        if (revision < 1 || frame < 1 || frame > FRAME_MASK) throw new IllegalArgumentException("Invalid remote screen frame");
        return SCREEN_BASE + ((long) revision << FRAME_BITS) + frame;
    }

    public static boolean screen(long sample) { return sample >= SCREEN_BASE; }

    public static boolean matches(long sample, int revision) {
        return screen(sample) && ((sample - SCREEN_BASE) >>> FRAME_BITS) == revision;
    }

    private static long integer(JsonObject data, String field) { return data.get(field).getAsBigDecimal().longValueExact(); }

    private ZoneScreenWire() {}
}
