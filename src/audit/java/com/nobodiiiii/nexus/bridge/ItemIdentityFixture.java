package com.nobodiiiii.nexus.bridge;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

/** Common portable stacks, with each adapter responsible for real native reads and saves. */
public final class ItemIdentityFixture {
    private static final String[] ITEMS = {"coal", "charcoal", "bone_meal", "lapis_lazuli", "red_bed",
            "red_banner", "player_head", "firework_rocket", "firework_star", "pig_spawn_egg"};
    private static final String[] LEGACY_ITEMS = {"coal", "coal", "dye", "dye", "bed", "banner", "skull",
            "fireworks", "firework_charge", "spawn_egg"};
    private static final int[] LEGACY_NUMERIC_DAMAGE = {0, 1, 15, 4, 0, 0, 3, 0, 0, 90};
    private static final int[] LEGACY_NAMED_DAMAGE = {0, 1, 15, 4, 14, 1, 3, 0, 0, 0};
    private static final String MISSING = "minecraft:nexus_missing_item_fixture";
    public static final int REPLACED = ITEMS.length;
    public static final int CLEARED = REPLACED + 1;
    public static final int MOVED = CLEARED + 1;

    public interface NativeAccess {
        String inventoryAndDrop(String portableStack, boolean unavailable) throws Exception;
        String chest(String portableItems, boolean edit) throws Exception;
    }

    private ItemIdentityFixture() {}

    public static void verify(String version, NativeAccess access) throws Exception {
        StringJoiner items = new StringJoiner(",", "[", "]");
        for (int slot = 0; slot < ITEMS.length; slot++) {
            String id = "minecraft:" + ITEMS[slot];
            String portable = stack(id, 1, slot);
            String drop = access.inventoryAndDrop(portable, "1.7.10".equals(version) && "minecraft:red_banner".equals(id));
            verifyStack(id, 1, -1, SnbtFields.parse(drop));
            items.add(portable);
        }
        items.add(stack(MISSING, 3, REPLACED));
        items.add(stack(MISSING, 1, CLEARED));

        Map<Integer, SnbtFields> saved = chestItems(access.chest(items.toString(), false));
        check(saved.size() == ITEMS.length + 2, "Native chest save lost an occupied slot");
        for (int slot = 0; slot < ITEMS.length; slot++) verifyStack("minecraft:" + ITEMS[slot], 1, slot, saved.get(slot));
        verifyStack(MISSING, 3, REPLACED, saved.get(REPLACED));
        verifyStack(MISSING, 1, CLEARED, saved.get(CLEARED));

        String edited = access.chest(items.toString(), true);
        Map<Integer, SnbtFields> recaptured = chestItems(edited);
        verifyStack("minecraft:stick", 1, REPLACED, recaptured.get(REPLACED));
        verifyStack(MISSING, 2, MOVED, recaptured.get(MOVED));
        check(!recaptured.containsKey(CLEARED), "Removed envelope returned during native recapture");
        String replayed = access.chest(SnbtFields.parse(edited).raw("Items"), false);
        Map<Integer, SnbtFields> reloaded = chestItems(replayed);
        check(recaptured.keySet().equals(reloaded.keySet()), "Edited chest replay changed its occupied slots");
        for (Map.Entry<Integer, SnbtFields> item : recaptured.entrySet()) {
            SnbtFields expected = item.getValue();
            verifyStack(expected.get("id"), expected.integer("Count", 0), item.getKey(), reloaded.get(item.getKey()));
        }
        System.out.println("PASS " + version + " item identities across native inventory stacks, chests, and drops");
    }

    private static String stack(String id, int count, int slot) {
        return "{id:" + SnbtFields.quote(id) + ",Count:" + count + "b,Slot:" + slot + "b}";
    }

    public static String unplacedStack(String id) {
        return "{id:" + SnbtFields.quote(id) + ",Count:1b}";
    }

    public static void verifyLegacyIdentity(String version, int slot, String id, int damage, String eggEntity) {
        boolean numeric = "1.7.10".equals(version);
        if (numeric && "red_banner".equals(ITEMS[slot])) {
            check("epoch_nexus:unavailable_item".equals(id), "A banner became native in 1.7.10");
            return;
        }
        int[] expectedDamage = numeric ? LEGACY_NUMERIC_DAMAGE : LEGACY_NAMED_DAMAGE;
        check(("minecraft:" + LEGACY_ITEMS[slot]).equals(id) && damage == expectedDamage[slot],
                "Wrong native form for " + ITEMS[slot] + ": " + id + "/" + damage);
        if (!numeric && "pig_spawn_egg".equals(ITEMS[slot]))
            check("minecraft:pig".equals(eggEntity), "1.12.2 pig egg does not carry the native EntityTag id");
    }

    private static void verifyStack(String id, int count, int slot, SnbtFields stack) throws Exception {
        check(stack != null && id.equals(stack.get("id")) && stack.integer("Count", 0) == count
                && stack.integer("Slot", -1) == slot && !stack.has("Damage"),
                "Expected canonical stack " + id + " x" + count + " at slot " + slot + ", got " + stack);
    }

    private static Map<Integer, SnbtFields> chestItems(String payload) throws Exception {
        Map<Integer, SnbtFields> result = new TreeMap<>();
        for (String raw : SnbtFields.list(SnbtFields.parse(payload).raw("Items"))) {
            SnbtFields item = SnbtFields.parse(raw);
            int slot = item.integer("Slot", -1);
            check(slot >= 0 && result.put(slot, item) == null, "Duplicate or absent native chest slot " + slot);
        }
        return result;
    }

    public static void addMapping(Map<String, Set<String>> identities, String raw, SnbtFields portable) throws Exception {
        String canonical = portable.get("id");
        if (raw.startsWith("minecraft:") && canonical.startsWith("minecraft:") && !portable.has("Damage")
                && !portable.has(LegacyItemVariants.SOURCE_VERSION)) {
            identities.computeIfAbsent(raw, ignored -> new TreeSet<>()).add(canonical);
        }
    }

    public static void writeMappings(Path output, String version, Map<String, Set<String>> identities) throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("version", version);
        report.put("identities", identities);
        RegistryCatalog.writeJson(output.resolve("item-projections-" + version + ".json"), report);
        System.out.println("Wrote " + version + " native readback for " + identities.size() + " item identities");
    }
}
