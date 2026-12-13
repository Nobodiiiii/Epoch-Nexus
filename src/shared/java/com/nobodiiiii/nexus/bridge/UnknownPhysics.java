package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Stable, conservative physical hints for a sealed source state. Zero is the historical placeholder. */
public final class UnknownPhysics {
    public static final String TAG="NexusPhysics";
    private static final int PASSABLE=16;
    private static final Set<String> PLANTS=new HashSet<>(Arrays.asList(
        "grass","short_grass","tall_grass","fern","large_fern","dead_bush","vine","glow_lichen",
        "dandelion","poppy","blue_orchid","allium","azure_bluet","oxeye_daisy","cornflower","lily_of_the_valley",
        "wither_rose","torchflower","pink_petals","sunflower","lilac","rose_bush","peony","spore_blossom",
        "azalea","flowering_azalea","brown_mushroom","red_mushroom","crimson_fungus","warped_fungus",
        "crimson_roots","warped_roots","nether_sprouts","hanging_roots","seagrass","tall_seagrass","kelp",
        "kelp_plant","sugar_cane","wheat","carrots","potatoes","beetroots","nether_wart","bamboo_sapling",
        "weeping_vines","weeping_vines_plant","twisting_vines","twisting_vines_plant","sweet_berry_bush",
        "water","flowing_water","lava","flowing_lava","redstone_wire","repeater","comparator","rail","lever","tripwire",
        "small_amethyst_bud","medium_amethyst_bud","large_amethyst_bud","amethyst_cluster"));
    private static final String[] PASSABLE_SUFFIXES={"_tulip","_sapling","_torch","_wall_torch","_rail","_button",
        "_pressure_plate","_sign","_banner","_carpet","_coral","_coral_fan","_coral_wall_fan"};

    private UnknownPhysics() {}

    public static boolean passable(int value) { return (sanitize(value)&PASSABLE)!=0; }
    public static int light(int value) { return sanitize(value)&15; }
    public static int sanitize(int value) { return value>=0 && value<32 ? value : 0; }

    public static int source(String state) {
        try {
            SnbtFields tag=SnbtFields.parse(state);
            String id=tag.get("Name");
            if(!id.startsWith("minecraft:"))return 0;
            String block=id.substring(10);
            int light=light(block,tag.compound("Properties"));
            if(PLANTS.contains(block) || "torch".equals(block) || "wall_torch".equals(block))return light|PASSABLE;
            for(String suffix:PASSABLE_SUFFIXES)if(block.endsWith(suffix))return light|PASSABLE;
            return light;
        } catch(IOException malformed) { return 0; }
    }

    private static int light(String block,SnbtFields properties) throws IOException {
        switch(block) {
            case "lava":case "flowing_lava":case "glowstone":case "sea_lantern":case "shroomlight":
            case "lantern":case "jack_o_lantern":case "end_portal":case "end_gateway":return 15;
            case "torch":case "wall_torch":case "end_rod":return 14;
            case "soul_lantern":case "soul_torch":case "soul_wall_torch":case "crying_obsidian":return 10;
            case "amethyst_cluster":return 5;
            case "large_amethyst_bud":return 4;
            case "medium_amethyst_bud":return 2;
            case "small_amethyst_bud":return 1;
            case "magma_block":case "brewing_stand":case "brown_mushroom":return 1;
            case "redstone_torch":case "redstone_wall_torch":return "false".equals(properties.get("lit"))?0:7;
            case "redstone_lamp":return "true".equals(properties.get("lit"))?15:0;
            case "furnace":case "blast_furnace":case "smoker":return "true".equals(properties.get("lit"))?13:0;
            case "candle":return "true".equals(properties.get("lit"))?3*Math.max(1,Math.min(4,properties.integer("candles",1))):0;
            default:return block.endsWith("_froglight")?15:0;
        }
    }
}
