package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

/** Target-native color profiles usable by the mesh worker without a game world. */
public final class PortalBiome {
    private static final Type PROFILE = new TypeToken<Map<String,PortalBiome>>() {}.getType();
    private static final Gson JSON = new Gson();
    public final int grass, foliage, water, sky, fog;
    public final boolean snow;

    public PortalBiome(int grass,int foliage,int water,int sky,int fog) {
        this(grass,foliage,water,sky,fog,false);
    }

    public PortalBiome(int grass,int foliage,int water,int sky,int fog,boolean snow) {
        this.grass=grass; this.foliage=foliage; this.water=water; this.sky=sky; this.fog=fog;
        this.snow=snow;
    }

    static void publish(String world,String dimension,Map<String,PortalBiome> palette) {
        Appearance.publishAuxiliary(profileName(world,dimension),JSON.toJson(palette,PROFILE));
    }

    private static String profileName(String world,String dimension) {
        return "biomes-"+Appearance.key(world+"|"+dimension)+".json";
    }

    static Map<String,PortalBiome> read(String instance,String world,String dimension) throws IOException {
        Path path=Appearance.auxiliary(instance,profileName(world,dimension));
        if(path==null || !Files.isRegularFile(path) || Files.size(path)>2*1024*1024) return Collections.emptyMap();
        Map<String,PortalBiome> colors=JSON.fromJson(new String(Files.readAllBytes(path), StandardCharsets.UTF_8),PROFILE);
        return colors!=null && colors.get("minecraft:plains")!=null ? colors : Collections.emptyMap();
    }

    static PortalBiome resolve(String id,Map<String,PortalBiome> palette,boolean legacy) {
        if (!palette.isEmpty()) {
            PortalBiome colors=palette.get(BiomeCompatibility.resolve(id,palette.keySet()));
            if(colors!=null) return colors;
        }
        int water=legacy ? 0xffffff : 0x3f76e4;
        switch (id) {
            case "minecraft:swamp": case "minecraft:swampland": case "minecraft:swamp_hills":
                return new PortalBiome(0x6a7039,0x6a7039,legacy ? 0xe0ffae : 0x617b64,0x7fb0fa,0xc0d8ff);
            case "minecraft:jungle": case "minecraft:jungle_hills": case "minecraft:sparse_jungle":
                return new PortalBiome(0x59c93c,0x30bb0b,water,0x77adff,0xc0d8ff);
            case "minecraft:desert": case "minecraft:savanna": case "minecraft:savanna_plateau":
                return new PortalBiome(0xbfb755,0xaea42a,water,0x6eb1ff,0xc0d8ff);
            case "minecraft:frozen_ocean": case "minecraft:snowy_plains": case "minecraft:ice_flats":
            case "minecraft:snowy_tundra":
                return new PortalBiome(0x80b497,0x60a17b,legacy ? 0xffffff : 0x3938c9,0x7fa1ff,0xc0d8ff,true);
            default:
                return new PortalBiome(0x91bd59,0x77ab2f,water,0x85aaff,0xc0d8ff);
        }
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof PortalBiome)) return false;
        PortalBiome b=(PortalBiome)other;
        return grass==b.grass && foliage==b.foliage && water==b.water && sky==b.sky && fog==b.fog && snow==b.snow;
    }

    @Override public int hashCode() { return java.util.Objects.hash(grass,foliage,water,sky,fog,snow); }
}
