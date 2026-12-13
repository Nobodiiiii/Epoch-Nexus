package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Native anchor, direction and art encodings for decorative actors. */
final class ActorHangingPayloads {
    private static final String PAINTING = "minecraft:painting", FRAME = "minecraft:item_frame";
    private static final String GLOW_FRAME = "minecraft:glow_item_frame", STAND = "minecraft:armor_stand";
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5", TRAILS = "1.20.1";
    private static final List<String> DISPLAYS = Arrays.asList("minecraft:block_display", "minecraft:item_display",
            "minecraft:text_display", "minecraft:interaction");
    private static final List<String> STAND_FIELDS = Arrays.asList("Pose", "Invisible", "Small", "ShowArms",
            "NoBasePlate", "Marker", "DisabledSlots");
    private static final List<String> NEW_ART = Arrays.asList("minecraft:earth", "minecraft:wind", "minecraft:water",
            "minecraft:fire");
    private static final int[] HORIZONTAL_X = {0, -1, 0, 1}, HORIZONTAL_Z = {1, 0, -1, 0};
    private static final int[] FRAME_DIRECTIONS = {3, 4, 2, 5}, LEGACY_DIR = {2, 1, 0, 3};
    private static final Map<String, Art> OLD_ART = new HashMap<>(), STOCK_ART = new HashMap<>();

    static {
        art(16, 16, "Kebab", "Aztec", "Alban", "Aztec2", "Bomb", "Plant", "Wasteland");
        art(32, 16, "Pool", "Courbet", "Sea", "Sunset", "Creebet");
        art(16, 32, "Wanderer", "Graham");
        art(32, 32, "Match", "Bust", "Stage", "Void", "SkullAndRoses", "Wither");
        art(64, 32, "Fighters");
        art(64, 64, "Pointer", "Pigscene", "BurningSkull");
        art(64, 48, "Skeleton", "DonkeyKong");
    }

    private ActorHangingPayloads() {}

    static boolean frame(String type) { return FRAME.equals(type) || GLOW_FRAME.equals(type); }

    static boolean requiredField(String type, String field) {
        return STAND.equals(type) && STAND_FIELDS.contains(field);
    }

    static void project(String type, String source, String target, SnbtFields tag) throws IOException {
        boolean toNumeric = NUMERIC.equals(target), fromNumeric = NUMERIC.equals(source);
        if (DISPLAYS.contains(type) && !TRAILS.equals(target)
                || GLOW_FRAME.equals(type) && (legacy(target) || NETHER.equals(target))
                || STAND.equals(type) && toNumeric) throw new IOException("Decoration has no target entity type");
        boolean painted = PAINTING.equals(type);
        if (!painted && !frame(type)) return;

        Art art = painted ? painting(source, target, tag) : null;
        String sourceFacing = fromNumeric ? "Direction" : painted && TRAILS.equals(source) ? "facing" : "Facing";
        int direction = direction(tag, sourceFacing, fromNumeric, !painted && !legacy(source));
        boolean vertical = direction < 0;
        if (vertical && legacy(target)) throw new IOException("Legacy frame cannot face up or down");
        int facing = vertical ? -direction - 1 : !painted && !legacy(target) ? FRAME_DIRECTIONS[direction] : direction;
        int x = integer(tag, "TileX"), y = integer(tag, "TileY"), z = integer(tag, "TileZ");
        if (fromNumeric != toNumeric) {
            int step = fromNumeric ? 1 : -1;
            int targetX = offset(x, step * HORIZONTAL_X[direction]);
            int targetZ = offset(z, step * HORIZONTAL_Z[direction]);
            moveAnchor(tag, art, fromNumeric, direction, x, y, z, targetX, targetZ);
            tag.number("TileX", targetX);
            tag.number("TileZ", targetZ);
        }
        tag.remove(sourceFacing);
        tag.remove("Dir");
        String targetFacing = toNumeric ? "Direction" : painted && TRAILS.equals(target) ? "facing" : "Facing";
        tag.raw(targetFacing, facing + "b");
        if (toNumeric) tag.raw("Dir", LEGACY_DIR[facing] + "b");

        if (!painted) frame(source, target, tag);
    }

    private static boolean legacy(String version) { return NUMERIC.equals(version) || NAMED.equals(version); }

    private static void art(int width, int height, String... titles) {
        for (String title : titles) {
            String id = "minecraft:" + title.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
            Art art = new Art(title, id, width, height);
            OLD_ART.put(title, art);
            STOCK_ART.put(id, art);
        }
    }

    private static Art painting(String source, String target, SnbtFields tag) throws IOException {
        String sourceKey = TRAILS.equals(source) ? "variant" : "Motive";
        String targetKey = TRAILS.equals(target) ? "variant" : "Motive";
        if (tag.has(TRAILS.equals(source) ? "Motive" : "variant"))
            throw new IOException("Conflicting painting variants");
        String value = tag.get(sourceKey);
        if (!legacy(source) && value.indexOf(':') < 0) value = "minecraft:" + value;
        Art art = (legacy(source) ? OLD_ART : STOCK_ART).get(value);
        if (art == null && (legacy(source) || legacy(target) || !value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || NEW_ART.contains(value) && !TRAILS.equals(target)))
            throw new IOException("Painting variant is unavailable in the target version");
        tag.remove(sourceKey);
        tag.put(targetKey, legacy(target) ? art.title : art == null ? value : art.id);
        return art;
    }

    private static int direction(SnbtFields tag, String key, boolean numeric, boolean threeDimensional)
            throws IOException {
        if (!"Direction".equals(key) && tag.has("Direction") || !"Facing".equals(key) && tag.has("Facing")
                || !"facing".equals(key) && tag.has("facing") || !numeric && tag.has("Dir"))
            throw new IOException("Conflicting hanging directions");
        if (numeric && tag.has("Dir")) {
            int alias = index(LEGACY_DIR, integer(tag, "Dir"));
            if (!tag.has(key)) return alias;
            if (integer(tag, key) != alias) throw new IOException("Conflicting 1.7.10 hanging directions");
        }
        int nativeDirection = integer(tag, key);
        if (threeDimensional) return nativeDirection == 0 || nativeDirection == 1 ? -nativeDirection - 1
                : index(FRAME_DIRECTIONS, nativeDirection);
        if (nativeDirection < 0 || nativeDirection >= HORIZONTAL_X.length) throw new IOException("Invalid hanging direction");
        return nativeDirection;
    }

    private static int index(int[] mapping, int value) throws IOException {
        for (int index = 0; index < mapping.length; index++) if (mapping[index] == value) return index;
        throw new IOException("Invalid hanging direction");
    }

    private static int integer(SnbtFields tag, String field) throws IOException {
        String raw = tag.raw(field);
        if (raw == null || !raw.matches("[-+]?[0-9]+[bBsSlL]?")) throw new IOException("Invalid hanging field " + field);
        return tag.integer(field, 0);
    }

    private static int offset(int position, int step) throws IOException {
        long shifted = (long) position + step;
        if (shifted < Integer.MIN_VALUE || shifted > Integer.MAX_VALUE) throw new IOException("Hanging anchor overflow");
        return (int) shifted;
    }

    private static void moveAnchor(SnbtFields tag, Art art, boolean legacySource, int facing,
                                   int x, int y, int z, int targetX, int targetZ) throws IOException {
        if (tag.has("Pos")) {
            double[] source = center(art, legacySource, facing, x, y, z);
            List<String> stored = SnbtFields.list(tag.raw("Pos"));
            if (stored.size() != source.length) throw new IOException("Invalid hanging position");
            for (int axis = 0; axis < source.length; axis++) if (decimal(stored.get(axis)) != source[axis])
                throw new IOException("Hanging position disagrees with its native anchor");
            double[] target = center(art, !legacySource, facing, targetX, y, targetZ);
            tag.raw("Pos", "[" + target[0] + "d," + target[1] + "d," + target[2] + "d]");
        }
        if (tag.has("Rotation")) {
            List<String> angles = SnbtFields.list(tag.raw("Rotation"));
            if (angles.size() != 2 || Math.IEEEremainder(decimal(angles.get(0)) - yaw(legacySource, facing), 360) != 0)
                throw new IOException("Hanging rotation disagrees with its native direction");
            tag.raw("Rotation", "[" + yaw(!legacySource, facing) + "f," + angles.get(1) + "]");
        }
    }

    private static double decimal(String raw) throws IOException {
        try {
            double value = Double.parseDouble(raw);
            if (Double.isFinite(value)) return value;
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid hanging position or rotation", invalid);
        }
        throw new IOException("Invalid hanging position or rotation");
    }

    private static int yaw(boolean old, int facing) { return (old && facing % 2 == 0 ? 2 - facing : facing) * 90; }

    private static double[] center(Art art, boolean old, int facing, int x, int y, int z) {
        double side = art != null && art.width % 32 == 0 ? 0.5 : 0;
        double up = art != null && art.height % 32 == 0 ? 0.5 : 0;
        int dx = HORIZONTAL_X[facing], dz = HORIZONTAL_Z[facing];
        if (old) {
            // 1.7.10 stores the backing block and performs each center calculation with floats.
            return new double[] {((float) x + 0.5f + dx * 0.5625f) + dz * (float) side,
                    (float) y + 0.5f + (float) up, ((float) z + 0.5f + dz * 0.5625f) - dx * (float) side};
        }
        return new double[] {x + 0.5 - dx * 0.46875 + dz * side, y + 0.5 + up,
                z + 0.5 - dz * 0.46875 - dx * side};
    }

    private static void frame(String source, String target, SnbtFields tag) throws IOException {
        if (legacy(target)) for (String flag : Arrays.asList("Fixed", "Invisible")) {
            if (tag.has(flag) && integer(tag, flag) != 0) throw new IOException("Legacy frame cannot express " + flag);
            tag.remove(flag);
        }
        if (!tag.has("ItemRotation")) return;
        boolean fromNumeric = NUMERIC.equals(source), toNumeric = NUMERIC.equals(target);
        int rotation = integer(tag, "ItemRotation");
        if (rotation < 0 || rotation >= (fromNumeric ? 4 : 8) || toNumeric && rotation % 2 != 0)
            throw new IOException("Target frame cannot express the item rotation");
        if (fromNumeric || toNumeric) tag.raw("ItemRotation", (fromNumeric ? rotation * 2 : rotation / 2) + "b");
    }

    private static final class Art {
        final String title, id;
        final int width, height;

        Art(String title, String id, int width, int height) {
            this.title = title;
            this.id = id;
            this.width = width;
            this.height = height;
        }
    }
}
