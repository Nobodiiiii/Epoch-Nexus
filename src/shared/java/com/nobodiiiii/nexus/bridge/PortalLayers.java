package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Vanilla block identities used by the offline model and older appearance files. */
final class PortalLayers {
    private static final Set<String> BLENDED=new HashSet<>(Arrays.asList("water","flowing_water","ice","frosted_ice",
            "slime","slime_block","honey_block","tinted_glass","nether_portal","portal","bubble_column"));
    private static final Set<String> CUT=new HashSet<>(Arrays.asList("glass","glass_pane","iron_bars","grass","short_grass",
            "tall_grass","fern","large_fern","dead_bush","vine","kelp","kelp_plant","seagrass","tall_seagrass","lily_pad",
            "cobweb","sugar_cane","bamboo","spawner","mob_spawner","chain","fire","soul_fire","tripwire","redstone_wire",
            "wheat","carrots","potatoes","beetroots","nether_wart","cocoa","sweet_berry_bush","mangrove_roots",
            "leaves","leaves2","tallgrass","double_plant","yellow_flower","red_flower","dandelion","poppy",
            "blue_orchid","allium","azure_bluet","oxeye_daisy","cornflower","lily_of_the_valley","wither_rose",
            "sunflower","lilac","rose_bush","peony","torchflower","pitcher_plant","torchflower_crop","pitcher_crop",
            "brown_mushroom","red_mushroom","crimson_fungus","warped_fungus","nether_sprouts","flowering_azalea",
            "azalea","cave_vines","cave_vines_plant","glow_lichen","hanging_roots","spore_blossom"));

    static Appearance.Layer vanilla(String name) {
        if(!name.startsWith("minecraft:")) return null;
        String block=name.substring(10);
        if(BLENDED.contains(block) || block.endsWith("_stained_glass") || block.endsWith("_stained_glass_pane"))
            return Appearance.Layer.TRANSLUCENT;
        if(CUT.contains(block) || block.endsWith("_leaves") || block.endsWith("_sapling") || block.endsWith("_torch")
                || block.equals("torch") || block.endsWith("_door") || block.endsWith("_trapdoor") || block.endsWith("_coral")
                || block.endsWith("_coral_fan") || block.endsWith("_coral_wall_fan") || block.endsWith("_rail")
                || block.equals("rail") || block.endsWith("_roots") || block.endsWith("_tulip")
                || block.startsWith("potted_")) return Appearance.Layer.CUTOUT;
        return null;
    }

    static boolean blocksEstimatedSky(String name) {
        if(vanilla(name)!=null) return false;
        if(!name.startsWith("minecraft:")) return true;
        String block=name.substring(10);
        return !(block.endsWith("_stairs") || block.endsWith("_slab") || block.endsWith("_fence")
                || block.endsWith("_fence_gate") || block.endsWith("_wall") || block.endsWith("_carpet")
                || block.equals("snow") || block.equals("snow_layer") || block.equals("ladder"));
    }

    static String internalFaces(String name) {
        if(!name.startsWith("minecraft:")) return "";
        String block=name.substring(10);
        if(block.equals("glass") || block.endsWith("_stained_glass") || block.equals("tinted_glass")
                || block.equals("ice") || block.equals("frosted_ice") || block.equals("honey_block")
                || block.equals("slime_block") || block.equals("slime") || block.endsWith("_glass_pane")
                || block.equals("glass_pane")) return block;
        return "";
    }

    static Appearance.Layer modelType(String type) {
        switch(type) {
            case "solid": case "minecraft:solid": return Appearance.Layer.SOLID;
            case "cutout": case "cutout_mipped": case "minecraft:cutout": case "minecraft:cutout_mipped":
                return Appearance.Layer.CUTOUT;
            case "translucent": case "minecraft:translucent": case "tripwire": case "minecraft:tripwire":
                return Appearance.Layer.TRANSLUCENT;
            default: return null;
        }
    }
}
