package com.nobodiiiii.nexus.bridge;

import java.util.Objects;

public final class LegacyItemVariantsTest {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2";

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }

    private static String name(String path) {
        return path == null ? null : "minecraft:" + path;
    }

    private static void variant(String version, String raw, int damage, String entity, String canonical) {
        equal(name(canonical), LegacyItemVariants.capture(version, name(raw), damage, name(entity)));
        LegacyItemVariants.Form local = LegacyItemVariants.project(version, name(canonical));
        equal(name(raw), local.item);
        equal(damage, local.damage);
        equal(name(entity), local.spawnEntity);
    }

    public static void main(String[] args) throws Exception {
        String[] legacyDyes = {"ink_sac", "red_dye", "green_dye", "cocoa_beans", "lapis_lazuli", "purple_dye", "cyan_dye",
                "light_gray_dye", "gray_dye", "pink_dye", "lime_dye", "yellow_dye", "light_blue_dye", "magenta_dye",
                "orange_dye", "bone_meal"};
        String[] bedColors = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray",
                "cyan", "purple", "blue", "brown", "green", "red", "black"};
        String[] skulls = {"skeleton_skull", "wither_skeleton_skull", "zombie_head", "player_head", "creeper_head", "dragon_head"};
        for (String version : new String[]{NUMERIC, NAMED}) {
            variant(version, "coal", 0, null, "coal");
            variant(version, "coal", 1, null, "charcoal");
            variant(version, "fireworks", 0, null, "firework_rocket");
            variant(version, "firework_charge", 0, null, "firework_star");
            for (int index = 0; index < legacyDyes.length; index++)
                variant(version, "dye", index, null, legacyDyes[index]);
            for (int index = 0; index < (NUMERIC.equals(version) ? 5 : 6); index++)
                variant(version, "skull", index, null, skulls[index]);
            for (String canonical : LegacyItemVariants.canonicalIds(version)) {
                LegacyItemVariants.Form form = LegacyItemVariants.project(version, canonical);
                equal(canonical, LegacyItemVariants.capture(version, form.item, form.damage, form.spawnEntity));
            }
            equal(null, LegacyItemVariants.capture(version, "other:dye", 0, null));
            equal(null, LegacyItemVariants.capture(version, name("coal"), 2, null));
            equal(null, LegacyItemVariants.capture(version, name("dye"), 16, null));
            equal(null, LegacyItemVariants.project(version, name("blue_dye")));
        }
        variant(NUMERIC, "bed", 0, null, "red_bed");
        for (int index = 0; index < bedColors.length; index++) {
            variant(NAMED, "bed", index, null, bedColors[index] + "_bed");
            variant(NAMED, "banner", 15 - index, null, bedColors[index] + "_banner");
        }
        variant(NUMERIC, "spawn_egg", 57, null, "zombified_piglin_spawn_egg");
        variant(NUMERIC, "spawn_egg", 90, null, "pig_spawn_egg");
        variant(NUMERIC, "spawn_egg", 98, null, "ocelot_spawn_egg");
        variant(NAMED, "spawn_egg", 0, "pig", "pig_spawn_egg");
        variant(NAMED, "spawn_egg", 0, "zombie_pigman", "zombified_piglin_spawn_egg");
        variant(NAMED, "spawn_egg", 0, "evocation_illager", "evoker_spawn_egg");
        variant(NAMED, "spawn_egg", 0, "vindication_illager", "vindicator_spawn_egg");
        equal(name("pig_spawn_egg"), LegacyItemVariants.capture(NAMED, LegacyItemVariants.SPAWN_EGG, 0, "pig"));
        equal(null, LegacyItemVariants.capture(NAMED, LegacyItemVariants.SPAWN_EGG, 90, "pig"));
        equal(null, LegacyItemVariants.capture(NAMED, LegacyItemVariants.SPAWN_EGG, 0, "other:pig"));
        equal(null, LegacyItemVariants.capture(NUMERIC, LegacyItemVariants.SPAWN_EGG, 63, null));
        equal(null, LegacyItemVariants.project(NAMED, name("bee_spawn_egg")));
        equal(null, LegacyItemVariants.project(NUMERIC, name("white_bed")));
        equal(null, LegacyItemVariants.project(NUMERIC, name("red_banner")));
        equal(null, LegacyItemVariants.project(NUMERIC, name("dragon_head")));
        equal(null, LegacyItemVariants.project(NUMERIC, name("wither_skeleton_spawn_egg")));

    }

}
