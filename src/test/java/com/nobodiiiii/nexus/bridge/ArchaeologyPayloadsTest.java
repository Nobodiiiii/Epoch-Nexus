package com.nobodiiiii.nexus.bridge;

public final class ArchaeologyPayloadsTest {
    private static final String[] OLDER = {"1.7.10", "1.12.2", "1.16.5", "1.18.2"};
    private static final String NATIVE = "1.20.1";
    private static final String SAND = "minecraft:suspicious_sand";
    private static final String GRAVEL = "minecraft:suspicious_gravel";
    private static final String POT = ArchaeologyPayloads.DECORATED_POT;
    private static final String BRUSHABLE = ArchaeologyPayloads.BRUSHABLE_BLOCK;

    public static void main(String[] args) throws Exception {
        String pending = "{id:'" + BRUSHABLE + "',LootTable:'minecraft:archaeology/trail_ruins_rare',LootTableSeed:9223372036854775000L}";
        String contents = "{id:'" + BRUSHABLE + "',item:{id:'minecraft:diamond',Count:1b,tag:{Custom:[L;4L,-7L]}}}";
        String spent = "{id:'" + BRUSHABLE + "',item:{id:'minecraft:air',Count:0b}}";
        String decorations = "{id:'" + POT + "',sherds:['minecraft:angler_pottery_sherd','minecraft:brick',"
                + "'minecraft:archer_pottery_sherd','minecraft:arms_up_pottery_sherd']}";

        for (String block : new String[] {SAND, GRAVEL}) {
            for (int dusted = 0; dusted <= 3; dusted++) {
                String state = state(block, "dusted:'" + dusted + "'");
                for (String payload : new String[] {pending, contents, spent}) checkRoundTrip(state, payload);
                check(BlockPayloads.convert(state, decorations, NATIVE).rejected, "A pot tile activated under a brushable block");
                check(BlockPayloads.cachedBlockEntityRequiresValidation(BRUSHABLE, false, "", NATIVE), "Native brushable tile bypassed validation");
                check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, state, NATIVE), "Parked brushable tile bypassed validation");
                check(!BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, state, "1.18.2"), "Old cache cannot rehydrate a brushable block");
            }
        }
        for (String facing : new String[] {"north", "east", "south", "west"}) {
            for (boolean cracked : new boolean[] {false, true}) {
                for (boolean waterlogged : new boolean[] {false, true}) {
                    String properties = "facing:'" + facing + "',cracked:'" + cracked + "',waterlogged:'" + waterlogged + "'";
                    String state = state(POT, properties);
                    checkRoundTrip(state, decorations);
                    check(BlockPayloads.convert(state, contents, NATIVE).rejected, "A brushable tile activated under a pot");
                    check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, state, NATIVE), "Parked pot bypassed validation");
                }
            }
        }

        check(!ArchaeologyPayloads.isBlockItem(BRUSHABLE), "Block entity ID became a portable item");
        check(!ArchaeologyPayloads.isTile(SAND), "Placeable block ID became a tile");
        check(!ArchaeologyPayloads.isBlockItem("example:decorated_pot"), "Mod block was taken for the stock pot");
        check(!BlockPayloads.convert(state("minecraft:sand", ""), null, NATIVE).rejected, "Ordinary sand uses archaeology projection");
    }

    private static void checkRoundTrip(String state, String payload) throws Exception {
        for (String old : OLDER) {
            BlockPayloads.Pair parked = BlockPayloads.convert(state, payload, old);
            check(parked.rejected && state.equals(parked.state) && payload.equals(parked.payload), "Unsupported cell was altered for " + old);
            check(BlockPayloads.convert(state, null, old).rejected, "Unsupported empty cell became native for " + old);
        }
        BlockPayloads.Pair resumed = BlockPayloads.convert(state, payload, NATIVE);
        check(!resumed.rejected && SnbtFields.parse(payload).toString().equals(SnbtFields.parse(resumed.payload).toString()),
                "Known native tile payload changed on re-entry");
        SnbtFields before = SnbtFields.parse(state);
        SnbtFields after = SnbtFields.parse(resumed.state);
        check(before.get("Name").equals(after.get("Name"))
                && before.compound("Properties").toString().equals(after.compound("Properties").toString()), "Native state properties changed");
    }

    private static String state(String id, String properties) {
        return "{Name:'" + id + "',Properties:{" + properties + "}}";
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
