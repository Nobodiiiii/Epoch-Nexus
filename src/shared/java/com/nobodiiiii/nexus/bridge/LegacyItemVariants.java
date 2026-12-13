package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Stock item identities from before flattening. Wear and arbitrary entity data are separate. */
public final class LegacyItemVariants {
    public static final String SOURCE_VERSION = "NexusLegacyItemVersion";
    public static final String SPAWN_EGG = "minecraft:spawn_egg";
    private static final String NAMESPACE = "minecraft:";
    private static final Set<String> LEGACY_IDS = new HashSet<>(Arrays.asList(
            "minecraft:coal", "minecraft:dye", "minecraft:bed", "minecraft:banner", "minecraft:skull",
            SPAWN_EGG, "minecraft:fireworks", "minecraft:firework_charge"));
    private static final String[] COLORS = {
            "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
            "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
    };
    private static final String[] DYES = {
            "ink_sac", "red_dye", "green_dye", "cocoa_beans", "lapis_lazuli", "purple_dye", "cyan_dye",
            "light_gray_dye", "gray_dye", "pink_dye", "lime_dye", "yellow_dye", "light_blue_dye",
            "magenta_dye", "orange_dye", "bone_meal"
    };
    private static final String[] SKULLS = {
            "skeleton_skull", "wither_skeleton_skull", "zombie_head", "player_head", "creeper_head", "dragon_head"
    };
    private static final Rules NUMERIC = new Rules(), NAMED = new Rules();

    static {
        for (Rules rules : Arrays.asList(NUMERIC, NAMED)) {
            rules.add("coal", 0, "coal");
            rules.add("coal", 1, "charcoal");
            rules.add("fireworks", 0, "firework_rocket");
            rules.add("firework_charge", 0, "firework_star");
            for (int damage = 0; damage < DYES.length; damage++) rules.add("dye", damage, DYES[damage]);
            int skulls = rules == NUMERIC ? 5 : SKULLS.length;
            for (int damage = 0; damage < skulls; damage++) rules.add("skull", damage, SKULLS[damage]);
        }
        NUMERIC.add("bed", 0, "red_bed");
        for (int color = 0; color < COLORS.length; color++) {
            NAMED.add("bed", color, COLORS[color] + "_bed");
            NAMED.add("banner", COLORS.length - 1 - color, COLORS[color] + "_banner");
        }
        // 1.7.10 EntityList.entityEggs, using the original numeric spawn-egg damage.
        String[] first = {"creeper", "skeleton", "spider", null, "zombie", "slime", "ghast", "zombified_piglin",
                "enderman", "cave_spider", "silverfish", "blaze", "magma_cube", null, null, "bat", "witch"};
        String[] second = {"pig", "sheep", "cow", "chicken", "squid", "wolf", "mooshroom", null, "ocelot", null, "horse"};
        for (int index = 0; index < first.length; index++)
            if (first[index] != null) NUMERIC.add("spawn_egg", 50 + index, first[index] + "_spawn_egg");
        for (int index = 0; index < second.length; index++)
            if (second[index] != null) NUMERIC.add("spawn_egg", 90 + index, second[index] + "_spawn_egg");
        NUMERIC.add("spawn_egg", 120, "villager_spawn_egg");
        // 1.12.2 EntityList.ENTITY_EGGS, with explicit renamed registry entries below.
        String[] named = {"bat", "blaze", "cave_spider", "chicken", "cow", "creeper", "donkey", "elder_guardian",
                "enderman", "endermite", "ghast", "guardian", "horse", "husk", "llama", "magma_cube", "mooshroom",
                "mule", "ocelot", "parrot", "pig", "polar_bear", "rabbit", "sheep", "shulker", "silverfish", "skeleton",
                "skeleton_horse", "slime", "spider", "squid", "stray", "vex", "villager", "witch", "wither_skeleton",
                "wolf", "zombie", "zombie_horse", "zombie_villager"};
        for (String entity : named) NAMED.addEgg(entity, entity);
        NAMED.addEgg("zombie_pigman", "zombified_piglin");
        NAMED.addEgg("evocation_illager", "evoker");
        NAMED.addEgg("vindication_illager", "vindicator");
    }

    private LegacyItemVariants() {}

    public static final class Form {
        public final String item, spawnEntity;
        public final int damage;

        private Form(String item, int damage, String spawnEntity) {
            this.item = item;
            this.damage = damage;
            this.spawnEntity = spawnEntity;
        }
    }

    private static final class Rules {
        final Map<String, Map<Integer, String>> byDamage = new HashMap<>();
        final Map<String, String> byEntity = new HashMap<>();
        final Map<String, Form> byCanonical = new HashMap<>();

        void add(String item, int damage, String canonical) {
            String itemId = NAMESPACE + item, canonicalId = NAMESPACE + canonical;
            byDamage.computeIfAbsent(itemId, unused -> new HashMap<>()).put(damage, canonicalId);
            byCanonical.put(canonicalId, new Form(itemId, damage, null));
        }

        void addEgg(String entity, String canonical) {
            String entityId = NAMESPACE + entity, canonicalId = NAMESPACE + canonical + "_spawn_egg";
            byEntity.put(entityId, canonicalId);
            byCanonical.put(canonicalId, new Form(SPAWN_EGG, 0, entityId));
        }
    }

    public static boolean legacyId(String id) {
        return LEGACY_IDS.contains(id);
    }

    private static Rules rules(String version) {
        if ("1.7.10".equals(version)) return NUMERIC;
        if ("1.12.2".equals(version)) return NAMED;
        return null;
    }

    public static String capture(String version, String item, int damage, String spawnEntity) {
        Rules rules = rules(version);
        if (rules == null) return null;
        if (rules == NAMED && SPAWN_EGG.equals(item)) {
            if (damage != 0 || spawnEntity == null) return null;
            String entityId = spawnEntity.indexOf(':') < 0 ? NAMESPACE + spawnEntity : spawnEntity;
            return rules.byEntity.get(entityId);
        }
        Map<Integer, String> variants = rules.byDamage.get(item);
        return variants == null ? null : variants.get(damage);
    }

    public static Form project(String version, String canonical) {
        Rules rules = rules(version);
        return rules == null ? null : rules.byCanonical.get(canonical);
    }

    public static Set<String> canonicalIds(String version) {
        Rules rules = rules(version);
        return rules == null ? Collections.emptySet() : Collections.unmodifiableSet(rules.byCanonical.keySet());
    }
}
