package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Stock spawner identities and tuning. Entity payloads can only change schemas when they contain an ID alone. */
final class SpawnerPayloads {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5", CAVES = "1.18.2", TRAILS = "1.20.1";
    private static final String[] TUNING = {"Delay", "MinSpawnDelay", "MaxSpawnDelay", "SpawnCount",
            "MaxNearbyEntities", "RequiredPlayerRange", "SpawnRange"};
    private static final Map<String, String> OLD_IDS = new HashMap<>(), COMMON_TO_OLD = new HashMap<>();
    private static final Map<String, String> NAMED_ALIASES = new HashMap<>(), COMMON_TO_NAMED = new HashMap<>();
    private static final Set<String> NAMED_ADDITIONS = ids("donkey elder_guardian endermite evoker guardian husk illusioner "
            + "llama mule parrot polar_bear rabbit shulker skeleton_horse stray vex vindicator wither_skeleton zombie_horse zombie_villager");
    private static final Set<String> NETHER_ADDITIONS = ids("bee cat cod dolphin drowned fox hoglin panda phantom piglin "
            + "piglin_brute pillager pufferfish ravager salmon strider trader_llama tropical_fish turtle wandering_trader zoglin");
    private static final Set<String> CAVES_ADDITIONS = ids("axolotl glow_squid goat");
    private static final Set<String> TRAILS_ADDITIONS = ids("allay camel frog sniffer tadpole warden");

    static {
        String[][] originals = {{"Bat", "bat"}, {"Blaze", "blaze"}, {"CaveSpider", "cave_spider"}, {"Chicken", "chicken"},
                {"Cow", "cow"}, {"Creeper", "creeper"}, {"EnderDragon", "ender_dragon"}, {"Enderman", "enderman"},
                {"EntityHorse", "horse"}, {"Ghast", "ghast"}, {"Giant", "giant"}, {"LavaSlime", "magma_cube"},
                {"MushroomCow", "mooshroom"}, {"Ozelot", "ocelot"}, {"Pig", "pig"}, {"PigZombie", "zombified_piglin"},
                {"Sheep", "sheep"}, {"Silverfish", "silverfish"}, {"Skeleton", "skeleton"}, {"Slime", "slime"},
                {"SnowMan", "snow_golem"}, {"Spider", "spider"}, {"Squid", "squid"}, {"Villager", "villager"},
                {"VillagerGolem", "iron_golem"}, {"Witch", "witch"}, {"WitherBoss", "wither"}, {"Wolf", "wolf"}, {"Zombie", "zombie"}};
        for (String[] pair : originals) {
            OLD_IDS.put(pair[0], "minecraft:" + pair[1]);
            COMMON_TO_OLD.put("minecraft:" + pair[1], pair[0]);
        }
        String[][] renames = {{"snowman", "snow_golem"}, {"villager_golem", "iron_golem"}, {"zombie_pigman", "zombified_piglin"},
                {"evocation_illager", "evoker"}, {"vindication_illager", "vindicator"}, {"illusion_illager", "illusioner"}};
        for (String[] pair : renames) {
            NAMED_ALIASES.put("minecraft:" + pair[0], "minecraft:" + pair[1]);
            COMMON_TO_NAMED.put("minecraft:" + pair[1], "minecraft:" + pair[0]);
        }
    }

    private static Set<String> ids(String paths) {
        Set<String> result = new HashSet<>();
        for (String path : paths.split(" ")) result.add("minecraft:" + path);
        return result;
    }

    private static boolean modern(String version) {
        return CAVES.equals(version) || TRAILS.equals(version);
    }

    private static String targetId(String entity, String target) {
        if (NUMERIC.equals(target)) return COMMON_TO_OLD.get(entity);
        if (COMMON_TO_OLD.containsKey(entity) || NAMED_ADDITIONS.contains(entity))
            return NAMED.equals(target) ? COMMON_TO_NAMED.getOrDefault(entity, entity) : entity;
        if (!NAMED.equals(target) && NETHER_ADDITIONS.contains(entity)
                || modern(target) && CAVES_ADDITIONS.contains(entity)
                || TRAILS.equals(target) && TRAILS_ADDITIONS.contains(entity)) return entity;
        return null;
    }

    private static String canonicalId(String value, boolean legacyString) {
        if (legacyString) return OLD_IDS.get(value);
        String name = value.indexOf(':') < 0 ? "minecraft:" + value : value;
        return NAMED_ALIASES.getOrDefault(name, name);
    }

    private static String simpleEntity(SnbtFields source) throws IOException {
        if (source.has("entity")) {
            if (source.keys().size() != 1) return null;
            source = source.compound("entity");
        }
        if (!source.has("id") || source.keys().size() != 1) return null;
        return canonicalId(source.get("id"), false);
    }

    private static boolean nativeShape(SnbtFields source, String version) throws IOException {
        if (NUMERIC.equals(version)) return source.has("EntityId");
        if (source.has("EntityId")) return false;
        return !source.has("SpawnData") || source.compound("SpawnData").has("entity") == modern(version);
    }

    static SnbtFields project(SnbtFields source, String target) throws IOException {
        return project(source, null, target);
    }

    static SnbtFields project(SnbtFields source, String sourceVersion, String target) throws IOException {
        try {
            return checkedProjection(source, sourceVersion, target);
        } catch (IOException invalid) {
            return null;
        }
    }

    private static SnbtFields checkedProjection(SnbtFields source, String sourceVersion, String target) throws IOException {
        if ("canonical".equals(target) || target.equals(sourceVersion) && nativeShape(source, target)) return source.copy();
        if (!(NUMERIC.equals(target) || NAMED.equals(target) || NETHER.equals(target) || modern(target))) return null;
        for (String key : TUNING) if (source.has(key)) {
            if (!source.raw(key).matches("[-+]?[0-9]+[sS]")) return null;
            int value = source.integer(key, -1);
            if (value < ("Delay".equals(key) ? -1 : 0) || value > Short.MAX_VALUE) return null;
        }
        String nativeSpawn;
        if (source.has("EntityId")) {
            if (source.has("SpawnData") && !source.compound("SpawnData").empty()) return null;
            nativeSpawn = canonicalId(source.get("EntityId"), true);
        } else {
            // New spawners can have no spawn entity. Legacy targets would initialize an active default.
            if (!source.has("SpawnData")) return null;
            nativeSpawn = simpleEntity(source.compound("SpawnData"));
        }
        if (nativeSpawn == null) return null;
        String localSpawn = targetId(nativeSpawn, target);
        if (localSpawn == null) return null;

        List<String> projectedPotentials = new ArrayList<>();
        long totalWeight = 0;
        if (source.has("SpawnPotentials")) for (String raw : SnbtFields.list(source.raw("SpawnPotentials"))) {
            SnbtFields entry = SnbtFields.parse(raw);
            String kind = entry.has("data") ? "data" : entry.has("Entity") ? "Entity" : "Type";
            String weightKey = "data".equals(kind) ? "weight" : "Weight";
            String entity = potential(entry, kind, weightKey);
            if (entity == null || !entry.has(weightKey) || !entry.raw(weightKey).matches("[-+]?[0-9]+")) return null;
            int weight = entry.integer(weightKey, 0);
            String local = targetId(entity, target);
            if (local == null || weight <= 0 || (totalWeight += weight) > Integer.MAX_VALUE) return null;
            projectedPotentials.add(encodePotential(local, weight, target));
        }

        SnbtFields out = source.copy();
        out.remove("EntityId");
        out.remove("SpawnData");
        out.remove("SpawnPotentials");
        if (NUMERIC.equals(target)) out.put("EntityId", localSpawn);
        else out.raw("SpawnData", entityTag(localSpawn, modern(target)));
        // An unweighted default generates a fallback singleton in 1.12.2/1.16.5 and no list in 1.7.10.
        if (!projectedPotentials.isEmpty() || modern(target))
            out.raw("SpawnPotentials", "[" + String.join(",", projectedPotentials) + "]");
        return out;
    }

    private static String potential(SnbtFields entry, String kind, String weight) throws IOException {
        if (!entry.has(kind)) return null;
        if ("Type".equals(kind)) {
            if (!Arrays.asList(kind, weight, "Properties").containsAll(entry.keys())
                    || entry.has("Properties") && !entry.compound("Properties").empty()) return null;
            return canonicalId(entry.get(kind), true);
        }
        return entry.keys().size() == 2 ? simpleEntity(entry.compound(kind)) : null;
    }

    private static String entityTag(String id, boolean nested) {
        String entity = "{id:" + SnbtFields.quote(id) + "}";
        return nested ? "{entity:" + entity + "}" : entity;
    }

    private static String encodePotential(String id, int weight, String target) {
        if (NUMERIC.equals(target)) return "{Type:" + SnbtFields.quote(id) + ",Properties:{},Weight:" + weight + "}";
        if (modern(target)) return "{data:" + entityTag(id, true) + ",weight:" + weight + "}";
        return "{Entity:" + entityTag(id, false) + ",Weight:" + weight + "}";
    }
}
