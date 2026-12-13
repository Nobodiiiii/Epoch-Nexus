package com.nobodiiiii.nexus.bridge;

/** Portable vanilla biome tint rules attached to the source model's tinted faces. */
public final class AppearanceTint {
    public static final int GRASS = 1, FOLIAGE = 2, WATER = 4;

    private AppearanceTint() {}

    public static int forState(String text) throws java.io.IOException {
        SnbtFields state = SnbtFields.parse(text);
        String name = state.get("Name");
        if ("minecraft:leaves".equals(name) && state.has("Properties")) {
            String variant = SnbtFields.parse(state.raw("Properties")).get("variant");
            if ("spruce".equals(variant) || "birch".equals(variant)) return 0;
        }
        if ("minecraft:double_plant".equals(name) && state.has("Properties")) {
            String variant = SnbtFields.parse(state.raw("Properties")).get("variant");
            if (!"double_grass".equals(variant) && !"double_fern".equals(variant)
                    && !"grass".equals(variant) && !"fern".equals(variant)) return 0;
        }
        return kind(name);
    }

    public static int kind(String name) {
        if (name == null || !name.startsWith("minecraft:")) return 0;
        switch (name.substring(10)) {
            case "grass_block": case "grass": case "short_grass": case "tallgrass":
            case "tall_grass": case "double_plant": case "fern": case "large_fern":
            case "reeds": case "sugar_cane":
                return GRASS;
            case "oak_leaves": case "jungle_leaves": case "acacia_leaves": case "dark_oak_leaves":
            case "mangrove_leaves": case "vine": case "leaves": case "leaves2":
                return FOLIAGE;
            case "water": return WATER;
            default:
                return 0;
        }
    }

    public static long pack(int grass, int foliage) {
        return (grass & 0xffffffL) | (foliage & 0xffffffL) << 24;
    }

    public static void apply(Appearance.Face face,int tintIndex,int biomeTint,int fixedColor) {
        face.tintIndex=tintIndex;
        face.biomeTint=biomeTint;
        switch (biomeTint) {
            case GRASS: face.color=face.tintReference=0x91bd59; break;
            case FOLIAGE: face.color=face.tintReference=0x77ab2f; break;
            case WATER: face.color=face.tintReference=fixedColor & 0xffffff; break;
            default: face.color=fixedColor & 0xffffff;
        }
    }

    static int fixed(String name,java.util.Map<String,String> properties) {
        switch (name) {
            case "minecraft:spruce_leaves": return 0x619961;
            case "minecraft:birch_leaves": return 0x80a755;
            case "minecraft:lily_pad": case "minecraft:waterlily": return 0x208030;
            case "minecraft:redstone_wire":
                String power=properties.getOrDefault("power","0");
                if (!power.matches("([0-9]|1[0-5])")) return 0xffffff;
                float amount=Integer.parseInt(power)/15f;
                int red=(int)(255*(amount==0 ? .3f : amount*.6f+.4f));
                int green=(int)(255*Math.max(0,amount*amount*.7f-.5f));
                return red<<16 | green<<8;
            default: return 0xffffff;
        }
    }

    static int color(Appearance.Face face,PortalBiome biome) {
        int target;
        switch (face.biomeTint) {
            case GRASS: target=biome.grass; break;
            case FOLIAGE: target=biome.foliage; break;
            case WATER: target=biome.water; break;
            default: return face.color;
        }
        return recolor(face.color,face.tintReference,target);
    }

    static int recolor(int color, int reference, int target) {
        return channel(color >>> 16, reference >>> 16, target >>> 16) << 16
                | channel(color >>> 8, reference >>> 8, target >>> 8) << 8 | channel(color, reference, target);
    }

    private static int channel(int color, int reference, int target) {
        return Math.min(255, (color & 255) * (target & 255) / Math.max(1, reference & 255));
    }
}
