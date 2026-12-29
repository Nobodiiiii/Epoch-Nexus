package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Stock damaging projectile fields beyond the shared flight state. */
public final class DamagingProjectilePayload {
    private static final String LARGE = "minecraft:fireball";
    private static final String SMALL = "minecraft:small_fireball";
    private static final String SKULL = "minecraft:wither_skull";
    private static final String DISPLAY = "@fireball_display";

    private DamagingProjectilePayload() {}

    public static boolean fireball(String id) { return LARGE.equals(id) || SMALL.equals(id) || SKULL.equals(id); }

    public static boolean legacyTile(String id) { return fireball(id); }

    static void project(String type, String source, String target, SnbtFields tag, SnbtFields carry, String state) throws IOException {
        if (SKULL.equals(type)) {
            if (state == null || DragonFireballState.flag(SnbtFields.parse(state), "Dangerous") == null
                    || tag.has("Dangerous")) throw new IOException("Wither skull has no verified native charge state");
            if (tag.has("Item") || tag.has("ExplosionPower") || carry.has(DISPLAY))
                throw new IOException("Unexpected fireball fields on a wither skull");
            return;
        }
        if (LARGE.equals(type) && tag.has("ExplosionPower")) {
            String raw = tag.raw("ExplosionPower");
            String integer = "-?(?:0|[1-9][0-9]*)";
            if (!raw.matches(integer + (byteStrength(source) ? "[bB]" : "")))
                throw new IOException("Invalid native fireball explosion strength");
            int power = tag.integer("ExplosionPower", 0);
            if (byteStrength(source)) {
                if (power < Byte.MIN_VALUE || power > Byte.MAX_VALUE)
                    throw new IOException("Invalid native fireball explosion byte");
                SnbtFields runtime = state == null ? new SnbtFields() : SnbtFields.parse(state);
                if (runtime.has("ExplosionPower") && !runtime.raw("ExplosionPower").matches(integer))
                    throw new IOException("Invalid live fireball explosion strength");
                int original = runtime.integer("ExplosionPower", power);
                if ((byte)original != power) throw new IOException("Native fireball strengths disagree");
                power = original;
            }
            if (byteStrength(target) && (power < Byte.MIN_VALUE || power > Byte.MAX_VALUE))
                throw new IOException("Fireball explosion strength exceeds the native byte range");
            tag.raw("ExplosionPower", Integer.toString(power) + (byteStrength(target) ? "b" : ""));
        }
        boolean displaySource = renderItem(source), displayTarget = renderItem(target);
        if (!displaySource && tag.has("Item")) throw new IOException("Unexpected legacy fireball display item");
        String item = displaySource ? tag.raw("Item") : carry.raw(DISPLAY);
        if (item != null) {
            SnbtFields stack = SnbtFields.parse(item);
            if (!stack.has("id") || !stack.has("Count") || !stack.raw("Count").matches("1[bB]"))
                throw new IOException("Invalid native fireball display item");
        }
        tag.raw("Item", displayTarget ? item : null);
        carry.raw(DISPLAY, displayTarget ? null : item);
    }

    private static boolean renderItem(String version) { return "1.16.5".equals(version) || byteStrength(version); }

    private static boolean byteStrength(String version) { return GameVersion.supports(version, GameVersion.Feature.BYTE_FIREBALL_POWER); }
}
