package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;

/** Translates native root fields whose meanings are shared by the source and target entities. */
final class ActorProjectiles {
    private static final String POTION = "minecraft:potion";
    private static final String ARROW = "minecraft:arrow";
    private static final String SPECTRAL_ARROW = "minecraft:spectral_arrow";
    private static final String CLOUD = "minecraft:area_effect_cloud";
    private static final String ARROW_EFFECTS = "CustomPotionEffects";
    private static final String CLOUD_EFFECTS = "Effects";
    private static final String SHOT = "HasBeenShot";
    private static final String[] TILE_POS = {"xTile", "yTile", "zTile"};

    private ActorProjectiles() {}

    private static boolean old(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    private static boolean arrow(String type) {
        return ARROW.equals(type) || SPECTRAL_ARROW.equals(type);
    }

    private static boolean shotField(String version) {
        return GameVersion.supports(version, GameVersion.Feature.PROJECTILE_SHOT);
    }

    static String potionItem(WorldObjects.Actor actor, SnbtFields entity) throws IOException {
        if (!POTION.equals(actor.type)) return null;
        if (actor.item != null) return actor.item;
        if ("1.7.10".equals(actor.version)) throw unsupported("A 1.7.10 thrown potion requires a portable source stack");
        String key = old(actor.version) ? "Potion" : "Item";
        if (!entity.has(key)) {
            if (old(actor.version)) throw unsupported("Missing legacy thrown potion item");
            return "{id:\"minecraft:splash_potion\",Count:1b}";
        }
        SnbtFields stack = entity.compound(key);
        String type = stack.get("id");
        if (!"minecraft:splash_potion".equals(type) && !"minecraft:lingering_potion".equals(type))
            throw unsupported("Non-potion item on thrown potion entity");
        if (old(actor.version) && stack.has("Damage")) {
            if (stack.integer("Damage", 0) != 0) throw unsupported("Unexpected legacy potion item damage");
            stack.remove("Damage");
        }
        if (stack.has("tag")) {
            String metadata = old(actor.version) ? ItemMetadata.captureLegacy(stack.raw("tag"), actor.version)
                    : ItemMetadata.canonicalize(stack.raw("tag"));
            stack.raw("tag", PotionMetadata.canonicalize(metadata));
        }
        return stack.toString();
    }

    static String translate(String type, String source, String target, SnbtFields data, SnbtFields pendingParticle,
                            String portableParticle,boolean embedded) throws IOException {
        if (POTION.equals(type)) {
            data.remove(old(source) ? "Potion" : "Item");
            if (data.has(old(source) ? "Item" : "Potion")) throw unsupported("Conflicting thrown potion item fields");
            data.remove("potionValue");
            flight(data, source, target, true);
        } else if (arrow(type)) {
            if (!embedded) flight(data, source, target, false);
            arrowFields(data, target, type);
        } else if (CLOUD.equals(type)) return cloud(data,source,target,pendingParticle,portableParticle);
        return null;
    }

    static void inactiveImpactState(String type,String source,String target,SnbtFields data,SnbtFields pending) throws IOException {
        if (!arrow(type)) return;
        if (!old(source) && old(target) && data.integer("inGround",0)==0 && data.has("inBlockState")) {
            pending.raw("InactiveBlockState",data.compound("inBlockState").toString());
            data.remove("inBlockState");
        } else if (old(source) && !old(target) && pending.has("InactiveBlockState")) {
            if (data.integer("inGround",0)==0 && !data.has("inBlockState"))
                data.raw("inBlockState",pending.raw("InactiveBlockState"));
            pending.remove("InactiveBlockState");
        }
    }

    private static void flight(SnbtFields data, String source, String target, boolean thrown) throws IOException {
        if ("1.7.10".equals(target) && data.integer("NoGravity", 0) != 0)
            throw unsupported("Projectile without gravity requires 1.12.2 or later");
        if (old(source) && old(target)) {
            if (!unboundTile(data, source)) throw unsupported("Embedded legacy projectile block requires conversion");
            if (thrown && !data.get("ownerName").isEmpty())
                throw unsupported("Legacy thrower collision state differs between 1.7.10 and 1.12.2");
            legacyTile(data, target);
        } else if (old(source)) {
            if (!unboundTile(data, source)) throw unsupported("Embedded legacy projectile cannot use modern block state");
            if (data.has("Owner") || data.has("LeftOwner") || !data.get("ownerName").isEmpty())
                throw unsupported("Legacy projectile owner or collision state cannot be resolved");
            removeLegacyTile(data);
            data.remove("ownerName");
            if (thrown) {
                if (data.integer("shake", 0) != 0) throw unsupported("Legacy thrown potion has active shake");
                data.remove("shake");
                data.remove("inGround");
            }
        } else if (old(target)) {
            if (data.has("Owner") || data.has("ownerName"))
                throw unsupported("Modern projectile owner or collision state requires a modern target");
            if (data.has("inBlockState") || data.integer("inGround", 0) != 0)
                throw unsupported("Embedded modern projectile requires a native block state");
            legacyTile(data, target);
            data.remove("LeftOwner");
            if (thrown) {
                data.raw("shake", "0b");
                data.raw("inGround", "0b");
                data.put("ownerName", "");
            }
        }
    }

    private static boolean unboundTile(SnbtFields data, String source) throws IOException {
        if (data.integer("inGround", 0) != 0) return false;
        for (String field : TILE_POS) if (data.integer(field, -1) != -1) return false;
        if (data.has("inData") && data.integer("inData", 0) != 0) return false;
        String block = data.get("inTile");
        if ("1.7.10".equals(source)) return block.isEmpty() || block.equals("-1b") || block.equals("0b");
        return block.isEmpty() || block.equals("minecraft:air") || block.equals("air");
    }

    private static void removeLegacyTile(SnbtFields data) {
        for (String field : TILE_POS) data.remove(field);
        data.remove("inTile");
        data.remove("inData");
    }

    private static void legacyTile(SnbtFields data, String target) {
        boolean oldest = "1.7.10".equals(target);
        for (String field : TILE_POS) data.raw(field, oldest ? "-1s" : "-1");
        if (oldest) data.raw("inTile", "0b");
        else data.put("inTile", "minecraft:air");
    }

    private static void arrowFields(SnbtFields data, String target, String type) throws IOException {
        String effects = data.raw(ARROW_EFFECTS);
        omitEmptyPotion(data);
        if ("1.7.10".equals(target)) {
            if (SPECTRAL_ARROW.equals(type) || data.has("Potion") || data.has("Color")
                    || effects != null && !SnbtFields.list(effects).isEmpty())
                throw unsupported("Arrow effects or color require 1.12.2 or later");
            data.remove(ARROW_EFFECTS);
            removeZero(data, "crit");
        } else if (effects != null) {
            data.raw(ARROW_EFFECTS, PotionMetadata.projectEffects(effects, target));
        }
        if (old(target)) {
            removeZero(data, "PierceLevel");
            removeZero(data, "ShotFromCrossbow");
            if (data.has("SoundEvent")) {
                if (!"minecraft:entity.arrow.hit".equals(data.get("SoundEvent")))
                    throw unsupported("Arrow impact sound requires a modern target");
                data.remove("SoundEvent");
            }
        }
    }

    private static void removeZero(SnbtFields data, String key) throws IOException {
        if (data.integer(key, 0) != 0) throw unsupported("Projectile field unavailable: " + key);
        data.remove(key);
    }

    private static void omitEmptyPotion(SnbtFields data) throws IOException {
        if (data.has("Potion") && ("minecraft:empty".equals(data.get("Potion")) || "empty".equals(data.get("Potion"))))
            data.remove("Potion");
    }

    static void shotState(String type, String source, String target, SnbtFields data, SnbtFields pending) throws IOException {
        if (!POTION.equals(type) && !arrow(type)) return;
        if (shotField(target)) {
            if (!data.has(SHOT)) {
                if (pending.has(SHOT)) data.raw(SHOT, pending.raw(SHOT));
                // The older entity was already launched. Importing it must not emit another shot event.
                else if (!shotField(source)) data.raw(SHOT, "1b");
            }
            pending.remove(SHOT);
        } else if (data.has(SHOT)) {
            int value = data.integer(SHOT, -1);
            if (value != 0 && value != 1) throw unsupported("Invalid projectile shot flag");
            pending.raw(SHOT, data.raw(SHOT));
            data.remove(SHOT);
        }
    }

    private static String cloud(SnbtFields data, String source, String target, SnbtFields pendingParticle,
                                String portableParticle) throws IOException {
        if ("1.7.10".equals(target)) throw unsupported("Area effect clouds require 1.12.2 or later");
        omitEmptyPotion(data);
        if (data.has(CLOUD_EFFECTS)) data.raw(CLOUD_EFFECTS, PotionMetadata.projectEffects(data.raw(CLOUD_EFFECTS), target));
        String particle = CloudParticles.translate(data,source,target,pendingParticle,portableParticle);
        if (old(source) == old(target)) return particle;
        if (old(source)) {
            if (data.has("OwnerUUIDMost") || data.has("OwnerUUIDLeast")) {
                if (data.has("Owner") || !data.has("OwnerUUIDMost") || !data.has("OwnerUUIDLeast"))
                    throw unsupported("Conflicting or incomplete cloud owner UUID");
                long high = longField(data, "OwnerUUIDMost"), low = longField(data, "OwnerUUIDLeast");
                data.raw("Owner", "[I;" + (int)(high >> 32) + ',' + (int)high + ',' + (int)(low >> 32) + ',' + (int)low + ']');
                data.remove("OwnerUUIDMost");
                data.remove("OwnerUUIDLeast");
            }
        } else {
            if (data.has("Owner")) {
                if (data.has("OwnerUUIDMost") || data.has("OwnerUUIDLeast")) throw unsupported("Conflicting cloud owner UUIDs");
                UUID owner = uuid(data.raw("Owner"));
                data.raw("OwnerUUIDMost", owner.getMostSignificantBits() + "L");
                data.raw("OwnerUUIDLeast", owner.getLeastSignificantBits() + "L");
                data.remove("Owner");
            }
        }
        return particle;
    }

    private static long longField(SnbtFields data, String name) throws IOException {
        String raw = data.raw(name);
        if (raw == null || !raw.matches("[-+]?[0-9]+[lL]")) throw unsupported("Invalid cloud owner UUID");
        return Long.parseLong(raw.substring(0, raw.length() - 1));
    }

    private static UUID uuid(String raw) throws IOException {
        if (!raw.startsWith("[I;") || !raw.endsWith("]")) throw unsupported("Invalid cloud owner UUID");
        String[] ints = raw.substring(3, raw.length() - 1).split(",");
        if (ints.length != 4) throw unsupported("Invalid cloud owner UUID");
        long high = ((long)Integer.parseInt(ints[0].trim()) << 32) | (Integer.parseInt(ints[1].trim()) & 0xffffffffL);
        long low = ((long)Integer.parseInt(ints[2].trim()) << 32) | (Integer.parseInt(ints[3].trim()) & 0xffffffffL);
        return new UUID(high, low);
    }

    static void alignExpected(String type, SnbtFields expected, SnbtFields observed) throws IOException {
        if (arrow(type)) {
            if (omitEmptyList(expected, observed, ARROW_EFFECTS)) return;
            if (!expected.has(ARROW_EFFECTS) || !observed.has(ARROW_EFFECTS)) return;
            List<String> required = SnbtFields.list(expected.raw(ARROW_EFFECTS));
            List<String> actual = SnbtFields.list(observed.raw(ARROW_EFFECTS));
            if (required.size() != actual.size()) throw unsupported("Native arrow lost custom effects");
            Map<String, ArrayDeque<String>> byFields = new HashMap<>();
            for (String effect : required) byFields.computeIfAbsent(effectKey(effect), ignored -> new ArrayDeque<>()).add(effect);
            StringJoiner ordered = new StringJoiner(",", "[", "]");
            for (String effect : actual) {
                ArrayDeque<String> queue = byFields.get(effectKey(effect));
                if (queue == null || queue.isEmpty()) throw unsupported("Native arrow changed a custom effect");
                ordered.add(queue.remove());
            }
            expected.raw(ARROW_EFFECTS, ordered.toString());
        } else if (CLOUD.equals(type)) {
            omitEmptyList(expected, observed, CLOUD_EFFECTS);
        }
    }

    private static boolean omitEmptyList(SnbtFields expected, SnbtFields observed, String field) throws IOException {
        if (!expected.has(field) || observed.has(field) || !SnbtFields.list(expected.raw(field)).isEmpty()) return false;
        expected.remove(field);
        return true;
    }

    private static String effectKey(String raw) throws IOException {
        SnbtFields effect = SnbtFields.parse(raw);
        int particles = effect.integer("ShowParticles", 1);
        return effect.get("Id").replaceFirst("[bBsSlL]$", "") + '/' + effect.integer("Duration", 0)
                + '/' + effect.integer("Amplifier", 0) + '/' + effect.integer("Ambient", 0)
                + '/' + particles + '/' + effect.integer("ShowIcon", particles);
    }

    private static IOException unsupported(String reason) {
        return new IOException(reason);
    }
}
