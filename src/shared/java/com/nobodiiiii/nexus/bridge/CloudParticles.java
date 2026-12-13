package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/** Converts the particle option persisted on an area-effect cloud. */
final class CloudParticles {
    private static final String PARTICLE = "Particle", FIRST = "ParticleParam1", SECOND = "ParticleParam2";
    private static final String LEGACY = "1.12.2", OLD_MODERN = "1.16.5";
    private static final String BARRIER = "minecraft:barrier", MARKER = "minecraft:block_marker minecraft:barrier";
    private static final Map<String,String> LEGACY_TO_MODERN = new HashMap<>(), MODERN_TO_LEGACY = new HashMap<>();

    static {
        name("explode", "poof");
        name("largeexplode", "explosion");
        name("hugeexplosion", "explosion_emitter");
        name("fireworksSpark", "firework");
        name("wake", "fishing");
        name("suspended", "underwater");
        // The old names share a native renderer. Prefer the named mycelium particle for a new reverse projection.
        name("townaura", "mycelium");
        name("depthsuspend", "mycelium");
        name("magicCrit", "enchanted_hit");
        name("largesmoke", "large_smoke");
        name("spell", "effect");
        name("instantSpell", "instant_effect");
        name("mobSpell", "entity_effect");
        name("mobSpellAmbient", "ambient_entity_effect");
        name("witchMagic", "witch");
        name("dripWater", "dripping_water");
        name("dripLava", "dripping_lava");
        name("angryVillager", "angry_villager");
        name("happyVillager", "happy_villager");
        name("enchantmenttable", "enchant");
        name("snowballpoof", "item_snowball");
        name("slime", "item_slime");
        name("droplet", "rain");
        name("mobappearance", "elder_guardian");
        name("dragonbreath", "dragon_breath");
        name("endRod", "end_rod");
        name("damageIndicator", "damage_indicator");
        name("sweepAttack", "sweep_attack");
        name("totem", "totem_of_undying");
        for (String id : new String[]{"bubble", "splash", "crit", "smoke", "note", "portal", "flame", "lava",
                "cloud", "heart", "barrier", "spit"}) name(id, id);
    }

    private CloudParticles() {}

    private static void name(String oldName, String modernName) {
        String resource = "minecraft:" + modernName;
        LEGACY_TO_MODERN.put(oldName,resource);
        MODERN_TO_LEGACY.putIfAbsent(resource,oldName);
    }

    static String registryIdentity(String id, String version) {
        if (!LEGACY.equals(version)) return id;
        String direct = LEGACY_TO_MODERN.get(id);
        if (direct != null) return direct;
        String optionType = legacyOptionType(id);
        return optionType == null ? id : optionType;
    }

    /** Returns a modern command only when the 1.12 adapter must resolve legacy numeric arguments. */
    static String translate(SnbtFields data, String source, String target, SnbtFields pending, String portable) throws IOException {
        if (LEGACY.equals(source)) {
            toModern(data,target,pending,portable);
            return null;
        }
        String option = data.get(PARTICLE);
        if (option.isEmpty()) option = "minecraft:entity_effect";
        String identity = identity(option,source);
        boolean unchanged = identity.equals(pending.get("Identity"));
        if (!unchanged) clear(pending);
        if (LEGACY.equals(target)) {
            String required = toLegacy(data,option,identity,pending);
            clear(pending);
            return required;
        }
        if (BARRIER.equals(identity)) data.put(PARTICLE, modernBarrier(target));
        return null;
    }

    static void confirmNative(SnbtFields pending, String projected, String saved, String version) throws IOException {
        if (pending.has("Identity") && pending.get("Identity").equals(identity(projected,version)))
            pending.put("Identity",identity(saved,version));
    }

    private static void toModern(SnbtFields data, String target, SnbtFields pending, String portable) throws IOException {
        String oldName = data.get(PARTICLE);
        if (oldName.isEmpty()) oldName = "mobSpell";
        int first = data.integer(FIRST,0), second = data.integer(SECOND,0);
        clear(pending);
        String name = LEGACY_TO_MODERN.get(oldName);
        if (name != null) {
            if (!oldName.equals(MODERN_TO_LEGACY.get(name)) || first != 0 || second != 0) {
                pending.put("Identity",name);
                pending.put("Name",oldName);
                pending.number(FIRST,first);
                pending.number(SECOND,second);
            }
            data.put(PARTICLE, BARRIER.equals(name) ? modernBarrier(target) : name);
        } else {
            String optionType = legacyOptionType(oldName);
            if (optionType == null || portable == null || !portable.startsWith(optionType + ' '))
                throw new IOException("No verified modern cloud particle for " + oldName);
            if (!"iconcrack".equals(oldName) && second != 0) {
                pending.put("Identity",identity(portable,target));
                pending.number(SECOND,second);
            }
            data.put(PARTICLE,portable);
        }
        data.remove(FIRST);
        data.remove(SECOND);
    }

    private static String toLegacy(SnbtFields data, String option, String identity, SnbtFields pending) throws IOException {
        String name = MODERN_TO_LEGACY.get(identity);
        if (name != null) {
            String savedName = pending.get("Name");
            if (identity.equals(LEGACY_TO_MODERN.get(savedName))) name = savedName;
            data.put(PARTICLE,name);
            data.number(FIRST,pending.integer(FIRST,0));
            data.number(SECOND,pending.integer(SECOND,0));
            return null;
        }
        if (option.startsWith("minecraft:item ") || blockOption(option)) {
            data.remove(PARTICLE);
            data.remove(FIRST);
            data.remove(SECOND);
            if (blockOption(option) && pending.has(SECOND)) data.number(SECOND,pending.integer(SECOND,0));
            return option;
        }
        throw new IOException("Cloud particle has no legacy equivalent: " + option);
    }

    private static String legacyOptionType(String name) {
        switch (name) {
            case "iconcrack": return "minecraft:item";
            case "blockcrack": return "minecraft:block";
            case "fallingdust": return "minecraft:falling_dust";
            default: return null;
        }
    }

    private static String modernBarrier(String version) {
        return OLD_MODERN.equals(version) ? BARRIER : MARKER;
    }

    private static boolean blockOption(String option) {
        return option.startsWith("minecraft:block ") || option.startsWith("minecraft:falling_dust ");
    }

    private static String identity(String option, String version) throws IOException {
        if (option.equals(modernBarrier(version))) return BARRIER;
        if (BARRIER.equals(option) || MARKER.equals(option)) throw new IOException("Wrong barrier particle for " + version);
        if (!blockOption(option)) return option;
        int bracket = option.indexOf('[');
        if (bracket < 0) return option;
        if (!option.endsWith("]")) throw new IOException("Invalid cloud particle block state");
        Map<String,String> properties = new TreeMap<>();
        String body = option.substring(bracket+1,option.length()-1);
        if (!body.isEmpty()) for (String prop : body.split(",",-1)) {
            String[] pair = prop.split("=",-1);
            if (pair.length != 2 || pair[0].isEmpty() || pair[1].isEmpty() || properties.put(pair[0],pair[1]) != null)
                throw new IOException("Invalid cloud particle block property " + prop);
        }
        if (properties.isEmpty()) return option.substring(0,bracket);
        StringJoiner ordered = new StringJoiner(",", "[", "]");
        for (Map.Entry<String,String> prop : properties.entrySet()) ordered.add(prop.getKey()+'='+prop.getValue());
        return option.substring(0,bracket) + ordered;
    }

    private static void clear(SnbtFields pending) {
        pending.remove("Identity");
        pending.remove("Name");
        pending.remove(FIRST);
        pending.remove(SECOND);
    }
}
