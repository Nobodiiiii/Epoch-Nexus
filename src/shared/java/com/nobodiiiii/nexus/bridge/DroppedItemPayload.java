package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Native dropped-stack fields that affect the active entity's pickup and expiry. */
public final class DroppedItemPayload {
    public static final String ID = "minecraft:item";
    public static final String PICKUP_DELAY = "PickupDelay";
    private static final String LEGACY = "1.7.10";
    private static final List<String> FIELDS = Arrays.asList("Health", "Age", "Lifespan", PICKUP_DELAY, "Owner", "Thrower");
    private static final List<String> VERSIONS = Arrays.asList(LEGACY, "1.12.2", "1.16.5", "1.18.2", "1.20.1");

    private DroppedItemPayload() {}

    static boolean reserved(String key) { return FIELDS.contains(key); }

    static void project(String source, String target, SnbtFields tag) throws IOException {
        if (!VERSIONS.contains(source) || !VERSIONS.contains(target)) throw new IOException("Unknown dropped-item version");
        boolean fromOldest = LEGACY.equals(source), toOldest = LEGACY.equals(target);
        int health = nativeShort(tag, "Health");
        int age = nativeShort(tag, "Age");
        if (fromOldest && health != (byte) health) throw new IOException("Invalid 1.7 dropped-item health byte");
        if (tag.has("Lifespan")) requireInt(tag, "Lifespan");
        if (!tag.has(PICKUP_DELAY)) {
            if (!source.equals(target)) throw new IOException("Dropped item has no verified pickup delay");
        } else {
            int delay = fromOldest ? requireInt(tag, PICKUP_DELAY) : nativeShort(tag, PICKUP_DELAY);
            if (fromOldest != toOldest && (delay < 0 || delay >= Short.MAX_VALUE || age == Short.MIN_VALUE))
                throw new IOException("Dropped-item timer behavior differs in 1.7");
            tag.raw(PICKUP_DELAY, Integer.toString(delay) + (toOldest ? "" : "s"));
        }
        if (fromOldest && !toOldest) tag.raw("Health", Integer.toString(health & 255) + "s");
        if (!fromOldest && toOldest) {
            if (health < 0 || health > 255) throw new IOException("Dropped-item health exceeds the 1.7 native byte");
            tag.raw("Health", Integer.toString((byte) health) + "s");
        }
        verifyIdentity(tag, "Owner", source, target);
        verifyIdentity(tag, "Thrower", source, target);
    }

    private static int nativeShort(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key) || !tag.raw(key).matches("[-+]?[0-9]+[sS]"))
            throw new IOException("Invalid native dropped-item short " + key);
        int value = tag.integer(key, 0);
        if ((short) value != value) throw new IOException("Invalid native dropped-item short width " + key);
        return value;
    }

    private static int requireInt(SnbtFields tag, String key) throws IOException {
        if (!tag.raw(key).matches("[-+]?[0-9]+")) throw new IOException("Invalid native dropped-item int " + key);
        return tag.integer(key, 0);
    }

    private static void verifyIdentity(SnbtFields tag, String field, String source, String target) throws IOException {
        if (!tag.has(field)) return;
        boolean named = namedIdentity(source);
        if (named != namedIdentity(target)) throw new IOException("Dropped-item " + field + " has no verified target identity");
        if ("Owner".equals(field) && ("1.20.1".equals(source) != "1.20.1".equals(target)))
            throw new IOException("Dropped-item owner pickup expiry differs in 1.20.1");
        if (named) {
            String raw = tag.raw(field);
            if (!raw.startsWith("\"") && !raw.startsWith("'")) throw new IOException("Invalid dropped-item name " + field);
        } else DragonFireballState.uuidArray(tag.raw(field));
    }

    private static boolean namedIdentity(String version) { return LEGACY.equals(version) || "1.12.2".equals(version); }
}
