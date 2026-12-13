package com.nobodiiiii.nexus.bridge;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

/** A saved native item and its portable readback must address the same map file. */
public final class MapStackFixture {
    @FunctionalInterface
    public interface RoundTrip {
        Result run(String source) throws Exception;
    }

    public static final class Result {
        private final SnbtFields nativeItem, portable;
        private final boolean archived;

        public Result(String nativeItem, String portable, boolean archived) throws Exception {
            this.nativeItem = SnbtFields.parse(nativeItem);
            this.portable = SnbtFields.parse(portable);
            this.archived = archived;
        }
    }

    private MapStackFixture() {}

    public static void verify(String version, RoundTrip adapter) throws Exception {
        boolean legacy = "1.7.10".equals(version) || "1.12.2".equals(version);
        verifyId(adapter.run("{id:'minecraft:filled_map',Count:1b,tag:{map:1234,Fixture:9}}"), 1234, legacy, false);
        verifyId(adapter.run("{id:'minecraft:filled_map',Count:1b,tag:{map:0,Fixture:9}}"), 0, legacy, false);
        verifyId(adapter.run("{id:'minecraft:filled_map',Count:1b,tag:{map:70000,Fixture:9}}"), 70000, legacy, legacy);
        System.out.println("PASS " + version + " native filled-map item IDs, including map 0 and the legacy range boundary");
    }

    private static void verifyId(Result result, int id, boolean legacy, boolean archived) throws Exception {
        check(result.archived == archived && MapStackIds.ID.equals(result.portable.get("id"))
                        && result.portable.compound("tag").integer("map", -1) == id
                        && result.portable.compound("tag").integer("Fixture", -1) == 9 && !result.portable.has("Damage"),
                "Map ID or unrelated metadata did not survive native readback");
        if (archived) return;
        if (legacy) {
            check((id + "s").equalsIgnoreCase(result.nativeItem.raw("Damage")) && !result.nativeItem.compound("tag").has("map"),
                    "Legacy map ID was not written as Damage");
        } else {
            check(!result.nativeItem.has("Damage") && Integer.toString(id).equals(result.nativeItem.compound("tag").raw("map")),
                    "Modern map ID was not written as tag.map INT");
        }
    }
}
