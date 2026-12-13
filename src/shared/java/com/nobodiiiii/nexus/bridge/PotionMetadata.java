package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.List;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Converts the item effect schema independently of the native potion item and registry. */
public final class PotionMetadata {
    public static final String LEGACY_DAMAGE = "NexusLegacyPotionDamage";
    private static final String EFFECTS = "CustomPotionEffects";
    private static final String COLOR = "CustomPotionColor";
    private static final String FACTOR = "FactorCalculationData";
    private static final String HIDDEN = "HiddenEffect";
    private static final String FORGE_ID = "forge:id";
    private static final Pattern RESOURCE = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern INTEGER = Pattern.compile("[-+]?[0-9]+[bBsSlL]?");
    private static final Pattern BYTE = Pattern.compile("[-+]?[0-9]+[bB]");
    private static final String[] NEW_EFFECT_NAMES = {"glowing", "levitation", "luck", "unluck", "slow_falling",
            "conduit_power", "dolphins_grace", "bad_omen", "hero_of_the_village", "darkness"};

    private PotionMetadata() {}

    public static boolean isPotion(String itemId) {
        return "minecraft:potion".equals(itemId) || "minecraft:splash_potion".equals(itemId)
                || "minecraft:lingering_potion".equals(itemId) || "minecraft:tipped_arrow".equals(itemId);
    }

    public static String effectIdentity(int number) {
        if (number <= 0) return null;
        if (number < PlayerCompatibility.LEGACY_EFFECTS.length)
            return "minecraft:" + PlayerCompatibility.LEGACY_EFFECTS[number];
        int added = number - PlayerCompatibility.LEGACY_EFFECTS.length;
        return added < NEW_EFFECT_NAMES.length ? "minecraft:" + NEW_EFFECT_NAMES[added] : null;
    }

    /** Keep unknown data opaque until a target can prove it can represent the stack. */
    public static String canonicalize(String raw) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        if (tag.has(LEGACY_DAMAGE)) return raw;
        try {
            normalize(tag);
            return tag.toString();
        } catch (IOException | IllegalArgumentException unsupported) {
            return raw;
        }
    }

    public static String project(String raw, String target) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        try {
            if (tag.has(LEGACY_DAMAGE)) {
                if (!"1.7.10".equals(target)) throw unsupported("Potion damage requires 1.7.10");
                return raw;
            }
            if (tag.has("Potion")) tag.put("Potion", resource(tag, "Potion"));
            if (tag.has(COLOR)) {
                if ("1.7.10".equals(target)) throw unsupported("Custom potion color requires 1.12.2 or later");
                integer(tag, COLOR, 0);
            }
            if (tag.has(EFFECTS)) tag.raw(EFFECTS, projectEffects(tag.raw(EFFECTS), target));
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid potion metadata", invalid);
        }
        return tag.toString();
    }

    private static void normalize(SnbtFields tag) throws IOException {
        if (tag.has("Potion")) tag.put("Potion", resource(tag, "Potion"));
        if (tag.has(EFFECTS)) tag.raw(EFFECTS, projectEffects(tag.raw(EFFECTS), null));
    }

    static String projectEffects(String raw, String target) throws IOException {
        StringJoiner converted = new StringJoiner(",", "[", "]");
        for (String member : SnbtFields.list(raw)) {
            converted.add(projectEffect(member, target).toString());
        }
        return converted.toString();
    }

    static SnbtFields projectEffect(String raw, String target) throws IOException {
        SnbtFields effect = SnbtFields.parse(raw);
        convertEffect(effect, target, null);
        return effect;
    }

    private static void convertEffect(SnbtFields effect, String target, String inherited) throws IOException {
        String id = effect.has("Id") ? effectId(effect) : inherited;
        if (id == null || inherited != null && !inherited.equals(id))
            throw unsupported("Potion effect has no identity or conflicts with its parent");
        if (effect.has(FORGE_ID) && !id.equals(resource(effect, FORGE_ID)))
            throw unsupported("Potion effect numeric and Forge identities conflict");
        effect.remove(FORGE_ID);
        if (effect.has("Id")) {
            if (target == null) effect.put("Id", id);
            else {
                effect.raw("Id", nativeId(id, target));
                if ("1.18.2".equals(target) || "1.20.1".equals(target)) effect.put(FORGE_ID, id);
            }
        }
        // Old game logic ties the icon to particles. Keeping a redundant icon would
        // override a later edit to that single live flag when returning to a newer version.
        if (effect.has("ShowIcon") && flag(effect, "ShowIcon", true) == flag(effect, "ShowParticles", true))
            effect.remove("ShowIcon");
        if (target != null) validateFields(effect, target);
        if (effect.has(HIDDEN)) {
            SnbtFields hidden = effect.compound(HIDDEN);
            convertEffect(hidden, target, id);
            effect.raw(HIDDEN, hidden.toString());
        }
    }

    private static String effectId(SnbtFields effect) throws IOException {
        String raw = effect.raw("Id");
        if (raw.startsWith("\"") || raw.startsWith("'")) return resource(effect, "Id");
        int id = integer(effect, "Id", 0);
        String name = effectIdentity(id);
        if (name == null) throw unsupported("Unknown numeric potion effect " + id);
        return name;
    }

    private static String nativeId(String name, String target) {
        int limit;
        switch (target) {
            case "1.7.10": limit = 23; break;
            case "1.12.2": limit = 27; break;
            case "1.16.5":
            case "1.18.2": limit = 32; break;
            case "1.20.1": limit = 33; break;
            default: throw unsupported("Unknown potion target " + target);
        }
        for (int id = 1; id <= limit; id++) {
            if (name.equals(effectIdentity(id))) return "1.20.1".equals(target) ? Integer.toString(id) : id + "b";
        }
        throw unsupported("Unavailable potion effect " + name);
    }

    private static void validateFields(SnbtFields effect, String target) throws IOException {
        boolean oldest = "1.7.10".equals(target);
        boolean old = oldest || "1.12.2".equals(target);
        boolean newest = "1.20.1".equals(target);
        int amplifier = integer(effect, "Amplifier", 0);
        int duration = integer(effect, "Duration", 0);
        if (amplifier < 0 || amplifier > Byte.MAX_VALUE || duration < (newest ? -1 : 0))
            throw unsupported("Unsupported potion effect amplifier or duration");
        flag(effect, "Ambient", false);
        boolean particles = flag(effect, "ShowParticles", true);
        boolean icon = flag(effect, "ShowIcon", particles);
        if ((old && icon != particles) || (oldest && !particles))
            throw unsupported("Unsupported potion effect visibility");
        if (old && effect.has(HIDDEN)) throw unsupported("Hidden potion effect requires 1.16.5 or later");
        if (effect.has(FACTOR)) {
            if (!newest) throw unsupported("Potion effect factor requires 1.20.1");
            effect.compound(FACTOR);
        }
        if (effect.has("CurativeItems")) {
            List<String> items = SnbtFields.list(effect.raw("CurativeItems"));
            if (oldest) {
                if (items.size() != 1) throw unsupported("Unsupported curative items in 1.7.10");
                SnbtFields milk = SnbtFields.parse(items.get(0));
                if (!milk.has("id") || !"minecraft:milk_bucket".equals(resource(milk, "id"))
                        || integer(milk, "Damage", 0) != 0 || integer(milk, "Count", 0) <= 0)
                    throw unsupported("Unsupported curative items in 1.7.10");
            }
        }
    }

    private static String resource(SnbtFields tag, String field) throws IOException {
        String raw = tag.raw(field);
        if (!(raw.startsWith("\"") || raw.startsWith("'"))) throw unsupported("Expected a string for " + field);
        String id = tag.get(field);
        if (id.indexOf(':') < 0) id = "minecraft:" + id;
        if (!RESOURCE.matcher(id).matches()) throw unsupported("Invalid potion identity " + id);
        return id;
    }

    private static int integer(SnbtFields tag, String field, int fallback) throws IOException {
        if (!tag.has(field)) return fallback;
        if (!INTEGER.matcher(tag.raw(field)).matches()) throw unsupported("Expected a number for " + field);
        return tag.integer(field, fallback);
    }

    private static boolean flag(SnbtFields tag, String field, boolean fallback) throws IOException {
        if (!tag.has(field)) return fallback;
        if (!BYTE.matcher(tag.raw(field)).matches()) throw unsupported("Expected a byte for " + field);
        int value = tag.integer(field, 0);
        if (value < Byte.MIN_VALUE || value > Byte.MAX_VALUE) throw unsupported("Invalid potion effect flag " + field);
        return value != 0;
    }

    private static IllegalArgumentException unsupported(String message) {
        return new IllegalArgumentException(message);
    }
}
