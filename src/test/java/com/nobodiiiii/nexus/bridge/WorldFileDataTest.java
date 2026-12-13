package com.nobodiiiii.nexus.bridge;

import java.util.StringJoiner;

public final class WorldFileDataTest {
    private static final String MODERN = "1.20.1", LEGACY = "1.7.10";

    public static void main(String[] args) throws Exception {
        WorldFileData.Native modern = new WorldFileData.Native();
        modern.mapHighWater = 12;
        modern.maps.put(4, map(40, -12));
        modern.scoreboard = "{Objectives:[{Name:'old',CriteriaName:'dummy',DisplayName:'{\"text\":\"Old\"}'}]}";
        WorldFileData first = WorldFileData.capture(MODERN, modern, null);
        WorldFileData saved = ChunkStore.JSON.fromJson(ChunkStore.JSON.toJson(first), WorldFileData.class);
        WorldFileData.Projection old = WorldFileData.project(saved, LEGACY, "dummy"::equals);
        check(old.nativeFiles.maps.size() == 1 && old.nativeFiles.maps.get(4).contains("0B,0B"),
                "Legacy map must have an encodable canvas");

        WorldFileData.Native live = new WorldFileData.Native();
        live.mapHighWater = 19;
        live.maps.put(4, legacyMap(40, 0));
        live.maps.put(10, legacyMap(4, 8)); // A stale destination file absent from the applied checkpoint.
        live.maps.put(19, legacyMap(12, 16));
        old.nativeFiles.mapHighWater = 18; // Local files bumped the allocation fence during native prepare.
        old.carry.rememberApplied();
        WorldFileData second = WorldFileData.capture(LEGACY, live, old.carry);
        check(second.sequence > first.sequence && second.mapHighWater == 19 && second.maps.size() == 2
                && !second.maps.containsKey(10) && second.maps.containsKey(19), "Map allocation fence admitted a stale map");
        WorldFileData.Projection returned = WorldFileData.project(second, MODERN, "dummy"::equals);
        SnbtFields updated = SnbtFields.parse(returned.nativeFiles.maps.get(4));
        check(updated.raw("colors").startsWith("[B;40B,-12B,") && updated.integer("locked", 0) == 1,
                "Returning canvas lost an old-version edit or supported source color");
        check(SnbtFields.list(SnbtFields.parse(returned.nativeFiles.scoreboard).raw("Objectives")).isEmpty(),
                "Deleted native objective revived in returned scoreboard");

        live.maps.remove(4);
        WorldFileData deleted = WorldFileData.capture(LEGACY, live, old.carry);
        check(!deleted.maps.containsKey(4) && deleted.mapHighWater == 19,
                "Map deletion restored a prior canvas or lowered the allocation fence");

    }

    private static String map(int first, int second) {
        return "{scale:1b,xCenter:0,zCenter:0,dimension:'minecraft:overworld',locked:1b,colors:" + colors(first, second) + "}";
    }

    private static String legacyMap(int first, int second) {
        return "{scale:1b,xCenter:0,zCenter:0,dimension:0,width:128s,height:128s,colors:" + colors(first, second) + "}";
    }

    private static String colors(int first, int second) {
        StringJoiner pixels = new StringJoiner(",", "[B;", "]");
        pixels.add(first + "B").add(second + "B");
        for (int index = 2; index < 16384; index++) pixels.add("0B");
        return pixels.toString();
    }

    private static void check(boolean condition, String problem) {
        if (!condition) throw new AssertionError(problem);
    }
}
