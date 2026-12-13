package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class MapWorldDataTest {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", TRAILS = "1.20.1";

    public static void main(String[] args) throws Exception {
        String current = MapWorldData.capture(body("\"minecraft:the_nether\"", "-42B,36B,-11B", false)
                + ",trackingPosition:0b,unlimitedTracking:1b,locked:1b,"
                + "banners:[{Pos:{X:1,Y:2,Z:3},Color:\"red\"}],frames:[{Pos:{X:4,Y:5,Z:6},Rotation:2,EntityId:17}]}",
                TRAILS, null);
        for (String version : new String[]{NUMERIC, NAMED, "1.16.5", "1.18.2", TRAILS}) {
            MapWorldData.Projection nativeMap = MapWorldData.project(current, version);
            SnbtFields projected = SnbtFields.parse(nativeMap.body);
            check(projected.integer("scale", -1) == 2 && projected.integer("xCenter", 0) == -128
                    && projected.integer("zCenter", 0) == 256, "Map layout changed");
            boolean legacy = NUMERIC.equals(version) || NAMED.equals(version);
            check(projected.get("dimension").equals(legacy ? "-1" : "minecraft:the_nether"), "Wrong native dimension");
            check(projected.has("width") == legacy && projected.has("height") == legacy, "Wrong native canvas shape");
            check(projected.has("locked") != legacy && projected.has("banners") != legacy && projected.has("frames") != legacy,
                    "Legacy map received unsupported extensions");
            if (NUMERIC.equals(version)) check(!projected.has("trackingPosition") && !projected.has("unlimitedTracking"),
                    "1.7 has no tracking flags");
            SnbtFields restored = SnbtFields.parse(MapWorldData.capture(nativeMap.body, version, nativeMap.witness));
            check(restored.raw("colors").startsWith("[B;-42B,36B,-11B,") && restored.integer("locked", -1) == 1
                    && restored.integer("trackingPosition", -1) == 0 && restored.integer("unlimitedTracking", -1) == 1
                    && restored.raw("banners").contains("red") && restored.raw("frames").contains("EntityId:17"),
                    "Map canvas or extensions did not roundtrip through " + version);
        }

        MapWorldData.Projection numeric = MapWorldData.project(current, NUMERIC);
        check(SnbtFields.parse(numeric.body).raw("colors").startsWith("[B;0B,36B,0B,"), "Unsafe palette reached 1.7");
        String repaint = numeric.body.replace("[B;0B,36B,0B,", "[B;4B,8B,0B,");
        SnbtFields repainted = SnbtFields.parse(MapWorldData.capture(repaint, NUMERIC, numeric.witness));
        check(repainted.raw("colors").startsWith("[B;4B,8B,-11B,"), "Archived pixels replaced a native repaint");
        String replacement = numeric.body.replace("\"xCenter\":-128", "\"xCenter\":-256");
        SnbtFields replaced = SnbtFields.parse(MapWorldData.capture(replacement, NUMERIC, numeric.witness));
        check(replaced.raw("colors").startsWith("[B;0B,36B,0B,") && replaced.integer("locked", -1) == 0
                        && "[]".equals(replaced.raw("banners")) && "[]".equals(replaced.raw("frames")),
                "Replaced map inherited archived pixels or decorations");
        MapWorldData.Projection modern = MapWorldData.project(current, TRAILS);
        SnbtFields editedMarkers = SnbtFields.parse(modern.body);
        editedMarkers.raw("banners", "[]");
        editedMarkers.raw("frames", "[]");
        SnbtFields cleared = SnbtFields.parse(MapWorldData.capture(editedMarkers.toString(), TRAILS, modern.witness));
        check("[]".equals(cleared.raw("banners")) && "[]".equals(cleared.raw("frames")), "Old map markers resurfaced");

        String modDimension = MapWorldData.capture(body("\"example:dimension\"", "4B,8B,12B", false) + "}", TRAILS, null);
        MapWorldData.Projection dormant = MapWorldData.project(modDimension, NUMERIC);
        check(SnbtFields.parse(dormant.body).integer("dimension", 0) == MapWorldData.LEGACY_DORMANT_DIMENSION,
                "Unknown map dimension became a live vanilla dimension");
        String viaLegacy = MapWorldData.capture(dormant.body, NUMERIC, dormant.witness);
        check("example:dimension".equals(SnbtFields.parse(MapWorldData.project(viaLegacy, TRAILS).body).get("dimension")),
                "Parked resource dimension failed restoration");
        String customNumeric = MapWorldData.capture(body("7", "4B,8B,12B", true) + "}", NAMED, null);
        MapWorldData.Projection modernDormant = MapWorldData.project(customNumeric, TRAILS);
        check(MapWorldData.DORMANT_DIMENSION.equals(SnbtFields.parse(modernDormant.body).get("dimension")),
                "Unknown legacy dimension became a live vanilla dimension");
        String viaModern = MapWorldData.capture(modernDormant.body, TRAILS, modernDormant.witness);
        check(SnbtFields.parse(MapWorldData.project(viaModern, NAMED).body).integer("dimension", -1) == 7,
                "Parked numeric dimension failed restoration");

        try {
            MapWorldData.capture("{dimension:'minecraft:overworld',xCenter:0,zCenter:0,scale:0b,colors:[B;1B]}", TRAILS, null);
            throw new AssertionError("Short canvas was accepted");
        } catch (IOException expected) {
            // The caller can retain the source as an opaque file.
        }
        mapStacks();
    }

    private static void mapStacks() throws IOException {
        String original = "{id:'minecraft:filled_map',Count:2b,Slot:5b,Damage:1234s,tag:{Fixture:9}}";
        SnbtFields portable = SnbtFields.parse(MapStackIds.captureLegacy(original));
        check(!portable.has("Damage") && portable.compound("tag").integer("map", 0) == 1234, "Map ID lost in capture");
        SnbtFields roundtrip = SnbtFields.parse(MapStackIds.projectLegacy(portable.toString()));
        check("1234s".equals(roundtrip.raw("Damage")) && !roundtrip.compound("tag").has("map")
                && roundtrip.integer("Count", 0) == 2 && roundtrip.integer("Slot", 0) == 5
                && roundtrip.compound("tag").integer("Fixture", 0) == 9, "Map ID, item metadata or slot lost");
        String zero = "{id:'minecraft:filled_map',Count:1b,Damage:0s}";
        check(SnbtFields.parse(MapStackIds.captureLegacy(zero)).compound("tag").integer("map", -1) == 0,
                "Map zero was treated as an absent reference");
        rejects(MapStackIds.ID, "{tag:{map:32768}}");
        rejects(MapStackIds.ID, "{Damage:2s,tag:{map:3}}");
        rejects(MapStackIds.ID, "{tag:{map:1s}}");
    }

    private static void rejects(String id, String fields) {
        try {
            MapStackIds.projectLegacy("{id:" + SnbtFields.quote(id) + ",Count:1b," + fields.substring(1));
            throw new AssertionError("Invalid map ID could bind to another canvas");
        } catch (IllegalArgumentException expected) {
            // The target seals this complete stack.
        }
    }

    private static String body(String dimension, String prefix, boolean legacy) {
        StringBuilder tag = new StringBuilder("{dimension:").append(dimension).append(",scale:2b,xCenter:-128,zCenter:256");
        if (legacy) tag.append(",width:128s,height:128s");
        tag.append(",colors:[B;").append(prefix);
        for (int i = 3; i < 16384; ++i) tag.append(",0B");
        return tag.append(']').toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
