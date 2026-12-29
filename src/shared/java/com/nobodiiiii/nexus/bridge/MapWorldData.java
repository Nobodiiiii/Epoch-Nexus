package com.nobodiiiii.nexus.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

/** The persistent data compound of a single vanilla map. */
public final class MapWorldData {
    public static final int LEGACY_DORMANT_DIMENSION = Integer.MIN_VALUE;
    public static final String DORMANT_DIMENSION = "epoch_nexus:unavailable_map_dimension";
    private static final String LEGACY_DIMENSION_VERSION = "NexusMapLegacyDimensionVersion";
    private static final String[] MODERN_FIELDS = {"locked", "banners", "frames"};
    private static final String[] TRACKING_FIELDS = {"trackingPosition", "unlimitedTracking"};
    private static final int WIDTH = 128, PIXELS = WIDTH * WIDTH;

    private MapWorldData() {}

    public static final class Projection {
        public final String body, witness;

        Projection(SnbtFields body, SnbtFields witness) {
            this.body = body.toString();
            this.witness = witness.empty() ? null : witness.toString();
        }
    }

    public static String capture(String nativeBody, String version, String evidence) throws IOException {
        int lastColor = maxColor(version);
        SnbtFields nativeMap = SnbtFields.parse(nativeBody);
        SnbtFields witness = evidence == null ? new SnbtFields() : SnbtFields.parse(evidence);
        if (legacy(version) && (number(nativeMap, "width", "sS") != WIDTH || number(nativeMap, "height", "sS") != WIDTH))
            throw new IOException("Unsupported historical map dimensions");
        SnbtFields canonical = core(nativeMap);
        if (!witness.empty() && (!version.equals(witness.get("version"))
                || !identity(nativeMap, version).equals(witness.raw("layout")))) witness = new SnbtFields();
        int nativeDimension = legacy(version) ? nativeDimension(nativeMap) : 0;
        boolean dormant = legacy(version) ? nativeDimension == LEGACY_DORMANT_DIMENSION
                : DORMANT_DIMENSION.equals(nativeMap.get("dimension"));
        if (dormant && witness.has("dimension")) {
            canonical.raw("dimension", witness.raw("dimension"));
            canonical.raw(LEGACY_DIMENSION_VERSION, witness.raw(LEGACY_DIMENSION_VERSION));
        } else if (legacy(version)) {
            String dimension = dimensionId(nativeDimension);
            if (dimension == null) {
                canonical.number("dimension", nativeDimension);
                canonical.put(LEGACY_DIMENSION_VERSION, version);
            } else canonical.put("dimension", dimension);
        } else canonical.put("dimension", modernDimension(nativeMap));

        byte[] colors = colors(nativeMap.raw("colors"));
        if (witness.has("colors")) restorePixels(colors, witness.get("colors"), lastColor);
        canonical.raw("colors", encodeColors(colors));
        for (String key : TRACKING_FIELDS) {
            SnbtFields current = "1.7.10".equals(version) ? witness : nativeMap;
            canonical.raw(key, flag(current, key, "trackingPosition".equals(key)));
        }
        SnbtFields modern = legacy(version) ? witness : nativeMap;
        canonical.raw("locked", flag(modern, "locked", false));
        for (String key : new String[]{"banners", "frames"}) canonical.raw(key, compounds(modern, key));
        return canonical.toString();
    }

    public static Projection project(String canonicalBody, String target) throws IOException {
        int lastColor = maxColor(target);
        SnbtFields canonical = SnbtFields.parse(canonicalBody);
        SnbtFields nativeMap = core(canonical);
        SnbtFields witness = new SnbtFields();
        if (canonical.has(LEGACY_DIMENSION_VERSION)) {
            String recordedVersion = canonical.get(LEGACY_DIMENSION_VERSION);
            if (!legacy(recordedVersion) || dimensionId(nativeDimension(canonical)) != null)
                throw new IOException("Invalid original map dimension");
            if (target.equals(recordedVersion)) nativeMap.number("dimension", nativeDimension(canonical));
            else parkDimension(canonical, target, nativeMap, witness);
        } else {
            String dimension = modernDimension(canonical);
            Integer id = legacyDimension(dimension);
            if (!legacy(target)) nativeMap.put("dimension", dimension);
            else if (id != null) nativeMap.number("dimension", id);
            else parkDimension(canonical, target, nativeMap, witness);
        }
        if (legacy(target)) {
            nativeMap.raw("width", WIDTH + "s");
            nativeMap.raw("height", WIDTH + "s");
        }

        byte[] colors = colors(canonical.raw("colors"));
        ByteArrayOutputStream unavailable = new ByteArrayOutputStream();
        for (int i = 0; i < colors.length; ++i) {
            if (((colors[i] & 255) >> 2) <= lastColor) continue;
            unavailable.write(i >> 8);
            unavailable.write(i);
            unavailable.write(colors[i]);
            colors[i] = 0;
        }
        if (unavailable.size() > 0) witness.put("colors", Base64.getEncoder().encodeToString(unavailable.toByteArray()));
        nativeMap.raw("colors", encodeColors(colors));

        SnbtFields tracking = "1.7.10".equals(target) ? witness : nativeMap;
        for (String key : TRACKING_FIELDS) tracking.raw(key, flag(canonical, key, "trackingPosition".equals(key)));
        SnbtFields modern = legacy(target) ? witness : nativeMap;
        modern.raw("locked", flag(canonical, "locked", false));
        for (String key : new String[]{"banners", "frames"}) modern.raw(key, compounds(canonical, key));
        if (legacy(target)) {
            for (String key : MODERN_FIELDS) if ("0b".equals(witness.raw(key)) || "[]".equals(witness.raw(key))) witness.remove(key);
            if ("1b".equals(witness.raw("trackingPosition"))) witness.remove("trackingPosition");
            if ("0b".equals(witness.raw("unlimitedTracking"))) witness.remove("unlimitedTracking");
        }
        if (!witness.empty()) {
            witness.put("version", target);
            witness.raw("layout", identity(nativeMap, target));
        }
        return new Projection(nativeMap, witness);
    }

    private static String identity(SnbtFields data, String version) throws IOException {
        SnbtFields layout = core(data);
        if (legacy(version)) layout.number("dimension", nativeDimension(data));
        else layout.put("dimension", modernDimension(data));
        return layout.toString();
    }

    private static void parkDimension(SnbtFields canonical, String target, SnbtFields nativeMap, SnbtFields witness) {
        if (legacy(target)) nativeMap.number("dimension", LEGACY_DORMANT_DIMENSION);
        else nativeMap.put("dimension", DORMANT_DIMENSION);
        witness.raw("dimension", canonical.raw("dimension"));
        witness.raw(LEGACY_DIMENSION_VERSION, canonical.raw(LEGACY_DIMENSION_VERSION));
    }

    private static SnbtFields core(SnbtFields source) throws IOException {
        int scale = number(source, "scale", "bB");
        if (scale < 0 || scale > 4) throw new IOException("Unsupported map scale");
        SnbtFields map = new SnbtFields();
        map.raw("scale", scale + "b");
        map.number("xCenter", number(source, "xCenter", ""));
        map.number("zCenter", number(source, "zCenter", ""));
        return map;
    }

    private static int number(SnbtFields tag, String key, String suffix) throws IOException {
        String raw = tag.raw(key);
        if (raw == null || !raw.matches("[-+]?[0-9]+" + (suffix.isEmpty() ? "" : "[" + suffix + "]")))
            throw new IOException("Invalid map number " + key);
        return tag.integer(key, 0);
    }

    private static int nativeDimension(SnbtFields map) throws IOException {
        String raw = map.raw("dimension");
        return number(map, "dimension", raw != null && raw.matches("[-+]?[0-9]+[bB]") ? "bB" : "");
    }

    private static String modernDimension(SnbtFields map) throws IOException {
        String dimension = map.get("dimension");
        if (!dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new IOException("Invalid map dimension " + dimension);
        return dimension;
    }

    private static String dimensionId(int id) {
        switch (id) {
            case -1: return "minecraft:the_nether";
            case 0: return "minecraft:overworld";
            case 1: return "minecraft:the_end";
            default: return null;
        }
    }

    private static Integer legacyDimension(String resource) {
        switch (resource) {
            case "minecraft:the_nether": return -1;
            case "minecraft:overworld": return 0;
            case "minecraft:the_end": return 1;
            default: return null;
        }
    }

    private static String flag(SnbtFields tag, String key, boolean fallback) throws IOException {
        if (!tag.has(key)) return fallback ? "1b" : "0b";
        String raw = tag.raw(key);
        if ("true".equals(raw) || "1b".equalsIgnoreCase(raw)) return "1b";
        if ("false".equals(raw) || "0b".equalsIgnoreCase(raw)) return "0b";
        throw new IOException("Invalid map flag " + key);
    }

    private static String compounds(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key)) return "[]";
        String raw = tag.raw(key);
        for (String member : SnbtFields.list(raw)) SnbtFields.parse(member);
        return raw;
    }

    private static byte[] colors(String raw) throws IOException {
        if (raw == null || !raw.startsWith("[B;") || !raw.endsWith("]")) throw new IOException("Map needs a typed byte canvas");
        String[] values = raw.substring(3, raw.length() - 1).split(",", -1);
        if (values.length != PIXELS) throw new IOException("Map canvas must be 128 by 128");
        byte[] out = new byte[PIXELS];
        try {
            for (int i = 0; i < values.length; ++i) {
                String value = values[i].trim();
                if (!value.endsWith("b") && !value.endsWith("B")) throw new NumberFormatException(value);
                out[i] = Byte.parseByte(value.substring(0, value.length() - 1));
            }
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid map canvas byte", invalid);
        }
        return out;
    }

    private static String encodeColors(byte[] colors) {
        StringBuilder out = new StringBuilder(colors.length * 4).append("[B;");
        for (int i = 0; i < colors.length; ++i) {
            if (i > 0) out.append(',');
            out.append(colors[i]).append('B');
        }
        return out.append(']').toString();
    }

    private static void restorePixels(byte[] colors, String evidence, int lastColor) throws IOException {
        byte[] pixels;
        try {
            pixels = Base64.getDecoder().decode(evidence);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid carried map canvas", invalid);
        }
        if (pixels.length % 3 != 0 || pixels.length > PIXELS * 3) throw new IOException("Invalid carried map canvas");
        int previous = -1;
        for (int i = 0; i < pixels.length; i += 3) {
            int index = (pixels[i] & 255) << 8 | (pixels[i + 1] & 255);
            if (index <= previous || index >= PIXELS || ((pixels[i + 2] & 255) >> 2) <= lastColor)
                throw new IOException("Invalid carried map pixel");
            if (colors[index] == 0) colors[index] = pixels[i + 2];
            previous = index;
        }
    }

    private static boolean legacy(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    private static int maxColor(String version) throws IOException {
        switch (version) {
            case "1.7.10": return 35;
            case "1.12.2": return 51;
            case "1.16.5": return 58;
            case "1.18.2":
            case "1.20.1":
            case "1.21.1": return 61;
            default: throw new IOException("Unknown map version " + version);
        }
    }
}
