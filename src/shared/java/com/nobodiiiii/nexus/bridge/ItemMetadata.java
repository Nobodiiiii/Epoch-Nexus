package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Portable item metadata. A field can round-trip through native NBT without being usable by the item. */
public final class ItemMetadata {
    private static final String LEGACY_DISPLAY = "NexusLegacyItemDisplayV1";
    private static final String LEGACY_ENCHANTMENTS = "NexusLegacyItemEnchantmentsV1";
    private static final String APPLIED = "Enchantments", STORED = "StoredEnchantments", OLD_APPLIED = "ench";
    private static final Pattern RESOURCE_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern INTEGER = Pattern.compile("[-+]?[0-9]+[bBsSlL]?");
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList("display", APPLIED, STORED, OLD_APPLIED,
            LEGACY_DISPLAY, LEGACY_ENCHANTMENTS, "Fireworks", "Explosion", "SkullOwner", "BlockEntityTag",
            "AttributeModifiers", "Trim", "Charged", "ChargedProjectiles", "BucketVariantTag", "BucketEntityTag",
            "CanDestroy", "CanPlaceOn"));
    private static final Set<String> LEGACY_PATTERNS = new HashSet<>(Arrays.asList("b", "bl", "br", "tl", "tr",
            "bs", "ts", "ls", "rs", "cs", "ms", "drs", "dls", "ss", "cr", "sc", "bt", "tt", "bts", "tts",
            "ld", "rd", "lud", "rud", "mc", "mr", "vh", "hh", "vhr", "hhb", "bo", "cbo", "gra", "gru",
            "bri", "cre", "sku", "flo", "moj"));
    private static final Set<String> MODERN_PATTERNS = new HashSet<>(Arrays.asList("glb", "pig"));
    private static final Set<String> SLOTS = new HashSet<>(Arrays.asList("mainhand", "offhand", "feet", "legs", "chest", "head"));
    private static final Set<String> LEGACY_ATTRIBUTES = new HashSet<>(Arrays.asList("generic.maxHealth",
            "generic.followRange", "generic.knockbackResistance", "generic.movementSpeed", "generic.attackDamage",
            "horse.jumpStrength", "zombie.spawnReinforcements"));
    private static final Set<String> ATTRIBUTES_112 = new HashSet<>(Arrays.asList("generic.flyingSpeed",
            "generic.armor", "generic.armorToughness", "generic.attackSpeed", "generic.luck"));
    private static final Map<Integer, String> NAMES = new HashMap<>();
    private static final Map<String, Integer> NUMBERS = new HashMap<>();

    static {
        register(0, "protection", "fire_protection", "feather_falling", "blast_protection",
                "projectile_protection", "respiration", "aqua_affinity", "thorns", "depth_strider",
                "frost_walker", "binding_curse");
        register(16, "sharpness", "smite", "bane_of_arthropods", "knockback", "fire_aspect", "looting", "sweeping");
        register(32, "efficiency", "silk_touch", "unbreaking", "fortune");
        register(48, "power", "punch", "flame", "infinity");
        register(61, "luck_of_the_sea", "lure");
        register(70, "mending", "vanishing_curse");
    }

    private ItemMetadata() {}

    public static boolean handles(String key) { return FIELDS.contains(key); }

    public static boolean legacyAttributeRegistered(String attribute, String target) {
        return LEGACY_ATTRIBUTES.contains(attribute) || "1.12.2".equals(target) && ATTRIBUTES_112.contains(attribute);
    }

    private static void register(int first, String... names) {
        for (String name : names) {
            String id = "minecraft:" + name;
            NAMES.put(first, id);
            NUMBERS.put(id, first++);
        }
    }

    private static boolean legacy(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    private static boolean registered(int id, String version) {
        return NAMES.containsKey(id) && (!"1.7.10".equals(version)
                || id <= 7 || id >= 16 && id <= 21 || id >= 32 && id < 70);
    }

    public static String captureLegacy(String raw, String version) throws IOException {
        return captureLegacy(raw, version, "");
    }

    public static String captureLegacy(String raw, String version, String id) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        if (tag.has("display")) {
            try {
                SnbtFields display = tag.compound("display");
                SnbtFields projected = display.copy();
                try {
                    editText(projected, ItemMetadata::component);
                    tag.raw("display", projected.toString());
                } catch (IllegalArgumentException | IOException unsupported) {
                    tag.raw(LEGACY_DISPLAY, "1b");
                }
            } catch (IOException malformedDisplay) {
                tag.raw(LEGACY_DISPLAY, "1b");
            }
        }
        if (!nameEnchantments(tag, version)) tag.put(LEGACY_ENCHANTMENTS, version);
        normalizeCompoundFields(tag);
        preserveUnconverted(() -> banner(tag, id, false, true));
        preserveUnconverted(() -> adventurePredicates(tag, "CanDestroy", version, false, block -> true));
        preserveUnconverted(() -> adventurePredicates(tag, "CanPlaceOn", version, false, block -> true));
        return tag.toString();
    }

    /** Normalize source-independent fields in a portable tag. */
    public static String canonicalize(String raw) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        normalize(tag);
        return tag.toString();
    }

    private static void normalize(SnbtFields tag) {
        normalizeCompoundFields(tag);
        preserveUnconverted(() -> adventurePredicates(tag, "CanDestroy", "", false, block -> true));
        preserveUnconverted(() -> adventurePredicates(tag, "CanPlaceOn", "", false, block -> true));
        if (tag.has("display") && !tag.has(LEGACY_DISPLAY)) {
            try {
                SnbtFields display = tag.compound("display");
                editText(display, value -> {
                    String literal = plain(value);
                    return literal == null ? value : component(literal);
                });
                tag.raw("display", display.toString());
            } catch (IllegalArgumentException | IOException malformedDisplay) {
                // Keep unsupported fields available to the item envelope.
            }
        }
    }

    /** Project a copy. Unsupported semantics cause the caller to retain the original stack. */
    public static String project(String raw, String target) throws IOException {
        return project(raw, target, "", block -> false, attribute -> legacyAttributeRegistered(attribute, target));
    }

    public static String project(String raw, String target, String id, Predicate<String> blockRegistered,
                                 Predicate<String> attributeRegistered) throws IOException {
        SnbtFields tag = SnbtFields.parse(raw);
        boolean old = legacy(target);
        normalize(tag);
        try {
            if (tag.has(OLD_APPLIED) && tag.has(APPLIED)) throw unsupported("Conflicting applied enchantment fields");
            if (tag.has("display")) {
                SnbtFields display = tag.compound("display");
                if (tag.has(LEGACY_DISPLAY)) {
                    editText(display, old ? ItemMetadata::fits : ItemMetadata::component);
                } else {
                    editText(display, old ? ItemMetadata::legacyText : ItemMetadata::modernText);
                }
                tag.raw("display", display.toString());
            }
            tag.remove(LEGACY_DISPLAY);
            if (tag.has(LEGACY_ENCHANTMENTS)) {
                if (!target.equals(tag.get(LEGACY_ENCHANTMENTS))) throw unsupported("Legacy enchantments require their source version");
                tag.remove(LEGACY_ENCHANTMENTS);
            } else {
                if (tag.has(OLD_APPLIED)) throw unsupported("Unsupported numeric enchantments");
                if (tag.has(APPLIED)) {
                    String projected = projectEnchantments(tag.raw(APPLIED), target, old);
                    if (old) tag.remove(APPLIED);
                    tag.raw(old ? OLD_APPLIED : APPLIED, projected);
                }
                if (tag.has(STORED)) tag.raw(STORED, projectEnchantments(tag.raw(STORED), target, old));
            }
            fireworks(tag);
            if (tag.has("SkullOwner")) owner(tag, old);
            banner(tag, id, old, false);
            if (tag.has("AttributeModifiers")) modifiers(tag, target, old, attributeRegistered);
            if (tag.has("Trim") && !GameVersion.supports(target, GameVersion.Feature.ARMOR_TRIMS)
                    || old && (tag.has("Charged") || tag.has("ChargedProjectiles")
                        || tag.has("BucketVariantTag") || tag.has("BucketEntityTag")))
                throw unsupported("Item metadata requires a newer version");
            adventurePredicates(tag, "CanDestroy", target, true, blockRegistered);
            adventurePredicates(tag, "CanPlaceOn", target, true, blockRegistered);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Unsupported item metadata", invalid);
        }
        return tag.toString();
    }

    private static void normalizeCompoundFields(SnbtFields tag) {
        if (tag.has("SkullOwner")) preserveUnconverted(() -> owner(tag, false));
        if (tag.has("AttributeModifiers")) preserveUnconverted(() -> modifiers(tag, "", false, name -> true));
    }

    @FunctionalInterface
    private interface CompoundEdit { void run() throws IOException; }

    private static void preserveUnconverted(CompoundEdit edit) {
        try {
            edit.run();
        } catch (IOException | IllegalArgumentException unsupported) {
            // Keep unsupported source fields available for the stack envelope.
        }
    }

    private static void owner(SnbtFields tag, boolean old) throws IOException {
        tag.raw("SkullOwner", profile(tag, "SkullOwner", old).toString());
    }

    static SnbtFields profile(SnbtFields tag, String key, boolean old) throws IOException {
        SnbtFields owner;
        if (tag.raw(key).startsWith("{")) {
            owner = tag.compound(key);
        } else {
            owner = new SnbtFields();
            owner.put("Name", text(tag, key));
        }
        String name = owner.has("Name") ? text(owner, "Name") : "";
        if (owner.has("Id")) {
            UUID id = NbtUuid.read(owner, "Id");
            owner.raw("Id", old ? SnbtFields.quote(id.toString()) : NbtUuid.intArray(id));
        } else if (name.trim().isEmpty()) {
            throw unsupported("Skull owner has no name or UUID");
        }
        if (owner.has("Properties")) {
            SnbtFields properties = owner.compound("Properties");
            for (String property : properties.keys()) for (String raw : SnbtFields.list(properties.raw(property))) {
                SnbtFields entry = SnbtFields.parse(raw);
                text(entry, "Value");
                if (entry.has("Signature")) text(entry, "Signature");
            }
        }
        return owner;
    }

    private static void banner(SnbtFields tag, String id, boolean old, boolean capture) throws IOException {
        if (!tag.has("BlockEntityTag") || !(id.equals("minecraft:banner") || id.equals("minecraft:shield")
                || id.startsWith("minecraft:") && id.endsWith("_banner"))) return;
        SnbtFields data = tag.compound("BlockEntityTag");
        if (data.has("Base")) dye(data, "Base", old || capture);
        bannerPatterns(data, old || capture, old, !capture);
        tag.raw("BlockEntityTag", data.toString());
    }

    static void bannerPatterns(SnbtFields data, boolean invert, boolean old, boolean checkIdentity) throws IOException {
        if (!data.has("Patterns")) return;
        StringJoiner out = new StringJoiner(",", "[", "]");
        for (String raw : SnbtFields.list(data.raw("Patterns"))) {
            SnbtFields pattern = SnbtFields.parse(raw);
            String identity = text(pattern, "Pattern");
            if (checkIdentity && !LEGACY_PATTERNS.contains(identity) && (old || !MODERN_PATTERNS.contains(identity)))
                throw unsupported("Unknown banner pattern " + identity);
            dye(pattern, "Color", invert);
            out.add(pattern.toString());
        }
        if (invert) data.raw("Patterns", out.toString());
    }

    private static void dye(SnbtFields tag, String key, boolean invert) throws IOException {
        int color = number(tag, key);
        if (color < 0 || color > 15) throw unsupported("Invalid banner color " + key);
        if (invert) tag.number(key, 15 - color);
    }

    private static void modifiers(SnbtFields tag, String target, boolean old, Predicate<String> registered) throws IOException {
        StringJoiner out = new StringJoiner(",", "[", "]");
        for (String raw : SnbtFields.list(tag.raw("AttributeModifiers"))) {
            SnbtFields modifier = SnbtFields.parse(raw);
            String attribute = PlayerCompatibility.canonicalAttribute(text(modifier, "AttributeName"));
            if (!attribute.contains(":") && RESOURCE_ID.matcher("minecraft:" + attribute).matches())
                attribute = "minecraft:" + attribute;
            if (old) attribute = PlayerCompatibility.legacyAttribute(attribute);
            if ((!old && !RESOURCE_ID.matcher(attribute).matches()) || !registered.test(attribute))
                throw unsupported("Unavailable item attribute " + attribute);
            text(modifier, "Name");
            int operation = number(modifier, "Operation");
            if (operation < 0 || operation > 2 || !numeric(modifier.raw("Amount")))
                throw unsupported("Invalid item attribute amount or operation");
            if (modifier.has("Slot")) {
                String slot = text(modifier, "Slot");
                if ("1.7.10".equals(target) || !SLOTS.contains(slot)) throw unsupported("Unavailable item attribute slot " + slot);
            }
            boolean pair = modifier.has("UUIDMost") || modifier.has("UUIDLeast");
            if (pair && modifier.has("UUID")) throw unsupported("Conflicting item modifier UUID encodings");
            UUID uuid = pair ? NbtUuid.readPair(modifier, "UUIDMost", "UUIDLeast") : NbtUuid.read(modifier, "UUID");
            if (uuid.getMostSignificantBits() == 0 || uuid.getLeastSignificantBits() == 0)
                throw unsupported("Inactive item modifier UUID");
            if (old) {
                modifier.remove("UUID");
                modifier.raw("UUIDMost", uuid.getMostSignificantBits() + "L");
                modifier.raw("UUIDLeast", uuid.getLeastSignificantBits() + "L");
            } else {
                modifier.remove("UUIDMost");
                modifier.remove("UUIDLeast");
                modifier.raw("UUID", NbtUuid.intArray(uuid));
            }
            modifier.put("AttributeName", attribute);
            out.add(modifier.toString());
        }
        tag.raw("AttributeModifiers", out.toString());
    }

    private static boolean numeric(String raw) {
        if (raw == null || !raw.matches("[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?[bBsSlLfFdD]?")) return false;
        return Double.isFinite(Double.parseDouble(raw.replaceFirst("[bBsSlLfFdD]$", "")));
    }

    private static void fireworks(SnbtFields tag) throws IOException {
        if (tag.has("Explosion")) explosion(tag.compound("Explosion"));
        if (!tag.has("Fireworks")) return;
        SnbtFields rocket = tag.compound("Fireworks");
        if (rocket.has("Flight")) fireworkByte(rocket, "Flight", 127);
        if (rocket.has("Explosions"))
            for (String raw : SnbtFields.list(rocket.raw("Explosions"))) explosion(SnbtFields.parse(raw));
    }

    private static void explosion(SnbtFields star) throws IOException {
        if (star.has("Type")) fireworkByte(star, "Type", 4);
        if (star.has("Flicker")) fireworkByte(star, "Flicker", 1);
        if (star.has("Trail")) fireworkByte(star, "Trail", 1);
        for (String key : Arrays.asList("Colors", "FadeColors")) {
            if (star.has(key) && !star.raw(key).matches("\\[I;\\s*(?:[-+]?[0-9]+(?:\\s*,\\s*[-+]?[0-9]+)*)?\\s*\\]"))
                throw unsupported("Invalid firework color array " + key);
        }
    }

    private static void fireworkByte(SnbtFields tag, String key, int limit) throws IOException {
        if (!tag.raw(key).matches("[0-9]+[bB]") || tag.integer(key, -1) > limit)
            throw unsupported("Invalid firework " + key);
    }

    private static void adventurePredicates(SnbtFields tag, String key, String version, boolean project,
                                            Predicate<String> registered) throws IOException {
        if (!tag.has(key)) return;
        StringJoiner out = new StringJoiner(",", "[", "]");
        for (String raw : SnbtFields.list(tag.raw(key))) {
            String value = text(SnbtFields.parse("{predicate:" + raw + "}"), "predicate");
            String id = value.contains(":") ? value : "minecraft:" + value;
            if (!RESOURCE_ID.matcher(id).matches()) throw unsupported("Unsupported block predicate " + value);
            String mapped = adventureBlock(id, version, project);
            if (!registered.test(mapped)) throw unsupported("Unregistered adventure block " + mapped);
            out.add(id.equals(mapped) ? raw : SnbtFields.quote(mapped));
        }
        tag.raw(key, out.toString());
    }

    private static String adventureBlock(String id, String version, boolean project) {
        if (!project && legacy(version) && id.equals("minecraft:grass")) return "minecraft:grass_block";
        if (!project && id.equals("minecraft:grass_path")) return "minecraft:dirt_path";
        if (project && legacy(version)) {
            if (id.equals("minecraft:grass")) throw unsupported("Legacy grass has a different block identity");
            if (id.equals("minecraft:grass_block")) return "minecraft:grass";
        }
        if (project && (legacy(version) || version.equals("1.16.5")) && id.equals("minecraft:dirt_path"))
            return "minecraft:grass_path";
        return id;
    }

    private static void editText(SnbtFields display, UnaryOperator<String> converter) throws IOException {
        if (display.has("Name")) display.put("Name", converter.apply(text(display, "Name")));
        if (display.has("Lore")) {
            StringJoiner lines = new StringJoiner(",", "[", "]");
            for (String line : SnbtFields.list(display.raw("Lore"))) {
                SnbtFields field = SnbtFields.parse("{line:" + line + "}");
                lines.add(SnbtFields.quote(converter.apply(text(field, "line"))));
            }
            display.raw("Lore", lines.toString());
        }
    }

    static String text(SnbtFields fields, String key) throws IOException {
        String raw = fields.raw(key);
        if (raw == null || !(raw.startsWith("\"") || raw.startsWith("'")))
            throw unsupported("Expected an NBT string for " + key);
        return fields.get(key);
    }

    private static String component(String literal) {
        JsonObject json = new JsonObject();
        json.addProperty("text", literal);
        return fits(json.toString());
    }

    private static String fits(String value) {
        if (NbtStringParts.split(value).size() > 1) throw unsupported("Item text exceeds the native NBT string limit");
        return value;
    }

    static String plain(String value) {
        // Gson 2.2.4 requires a top-level container in strict mode.
        try (JsonReader reader = new JsonReader(new StringReader("[" + value + "]"))) {
            reader.beginArray();
            String literal;
            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                reader.beginObject();
                if (!reader.hasNext() || !"text".equals(reader.nextName()) || reader.peek() != JsonToken.STRING) return null;
                literal = reader.nextString();
                if (reader.hasNext()) return null;
                reader.endObject();
            } else if (reader.peek() == JsonToken.STRING && value.trim().startsWith("\"")) {
                literal = reader.nextString();
            } else return null;
            if (reader.hasNext()) return null;
            reader.endArray();
            return reader.peek() == JsonToken.END_DOCUMENT ? literal : null;
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static String legacyText(String value) {
        String literal = plain(value);
        if (literal == null) throw unsupported("Item name or lore is not a plain component");
        return fits(literal);
    }

    static String modernText(String value) {
        String trimmed = value.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[") && !trimmed.startsWith("\""))
            throw unsupported("Item display string has no component encoding");
        try {
            JsonElement json = new JsonParser().parse(trimmed);
            if (json.isJsonObject() || json.isJsonArray() || json.isJsonPrimitive() && json.getAsJsonPrimitive().isString())
                return fits(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid item display component", invalid);
        }
        throw unsupported("Invalid item display component");
    }

    private static boolean nameEnchantments(SnbtFields tag, String version) {
        try {
            if (tag.has(OLD_APPLIED) && tag.has(APPLIED)) return false;
            String applied = tag.has(OLD_APPLIED) ? nameNumeric(tag.raw(OLD_APPLIED), version) : null;
            String stored = tag.has(STORED) ? nameStored(tag.raw(STORED), version) : null;
            if (applied != null) {
                tag.remove(OLD_APPLIED);
                tag.raw(APPLIED, applied);
            }
            if (stored != null) tag.raw(STORED, stored);
            return true;
        } catch (IOException | IllegalArgumentException unsupported) {
            return false;
        }
    }

    private static String nameStored(String raw, String version) throws IOException {
        for (String member : SnbtFields.list(raw)) {
            String id = SnbtFields.parse(member).raw("id");
            if (id != null && INTEGER.matcher(id).matches()) return nameNumeric(raw, version);
        }
        return null;
    }

    private static String nameNumeric(String raw, String version) throws IOException {
        Set<Integer> ids = new HashSet<>();
        StringJoiner named = new StringJoiner(",", "[", "]");
        for (String member : SnbtFields.list(raw)) {
            SnbtFields entry = SnbtFields.parse(member);
            int id = number(entry, "id");
            validateLevel(entry);
            if (!registered(id, version) || !ids.add(id)) throw unsupported("Unknown or duplicate numeric enchantment " + id);
            entry.put("id", NAMES.get(id));
            named.add(entry.toString());
        }
        return named.toString();
    }

    private static String projectEnchantments(String raw, String target, boolean old) throws IOException {
        Set<String> identities = new HashSet<>();
        StringJoiner converted = new StringJoiner(",", "[", "]");
        for (String member : SnbtFields.list(raw)) {
            SnbtFields entry = SnbtFields.parse(member);
            String id = text(entry, "id");
            validateLevel(entry);
            if (!RESOURCE_ID.matcher(id).matches() || !identities.add(id)) throw unsupported("Invalid or duplicate enchantment " + id);
            if (old) {
                Integer number = NUMBERS.get(id);
                if (number == null || !registered(number, target)) throw unsupported("Unavailable legacy enchantment " + id);
                entry.raw("id", number + "s");
            }
            converted.add(entry.toString());
        }
        return converted.toString();
    }

    private static void validateLevel(SnbtFields entry) throws IOException {
        int level = number(entry, "lvl");
        if (level < 0 || level > 255) throw unsupported("Enchantment level outside the portable range");
    }

    private static int number(SnbtFields entry, String key) throws IOException {
        String raw = entry.raw(key);
        if (raw == null || !INTEGER.matcher(raw).matches()) throw unsupported("Invalid enchantment " + key);
        return entry.integer(key, -1);
    }

    private static IllegalArgumentException unsupported(String message) {
        return new IllegalArgumentException(message);
    }
}
