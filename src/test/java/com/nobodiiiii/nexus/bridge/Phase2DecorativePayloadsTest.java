package com.nobodiiiii.nexus.bridge;

public final class Phase2DecorativePayloadsTest {
    public static void main(String[] args) throws Exception {
        names();
        skulls();
        patternIdentity();
        simpleTiles();
    }

    private static void names() throws Exception {
        String literal = "{\"text\":\"literal name\",\"bold\":true}";
        for (String tile : new String[] {"banner", "enchanting_table"}) {
            SnbtFields tag = tile(tile);
            tag.put("CustomName", literal);
            String id = tag.get("id");
            check(Phase2DecorativePayloads.project(id, tag, "1.12.2", "canonical"), "Native legacy name did not capture");
            check(!tag.has("CustomName"), "Capture left an ambiguous legacy name");
            check(Phase2DecorativePayloads.project(id, tag, null, "1.20.1"), "Legacy name did not survive an unknown provenance");
            check(literal.equals(ItemMetadata.plain(tag.get("CustomName"))), "Legacy literal became styled text");
            check(Phase2DecorativePayloads.project(id, tag, "1.20.1", "1.12.2") && literal.equals(tag.get("CustomName")),
                    "Plain component did not return through the old native name field");
            tag.put("CustomName", "Changed");
            check(Phase2DecorativePayloads.project(id, tag, "1.12.2", "1.18.2")
                    && "Changed".equals(ItemMetadata.plain(tag.get("CustomName"))), "New legacy name did not replace old data");
            tag.remove("CustomName");
            check(Phase2DecorativePayloads.project(id, tag, "1.18.2", "1.12.2") && !tag.has("CustomName"), "Cleared name returned");
            tag.put("CustomName", literal);
            check(!Phase2DecorativePayloads.project(id, tag, "1.20.1", "1.12.2"), "Rich text was silently flattened");
        }
    }

    private static void skulls() throws Exception {
        SnbtFields skull = SnbtFields.parse("{id:'minecraft:skull',Owner:{Name:'NexusFixture',"
                + "Id:'00000001-0000-0002-0000-000300000004',Properties:{textures:[{Value:'YQ=='}]}}}");
        check(Phase2DecorativePayloads.project("minecraft:skull", skull, "1.7.10", "1.16.5") && !skull.has("Owner")
                && "[I;1,2,3,4]".equals(skull.compound("SkullOwner").raw("Id")), "Legacy skull owner UUID did not migrate");
        check(Phase2DecorativePayloads.project("minecraft:skull", skull, "1.16.5", "1.12.2") && !skull.has("SkullOwner")
                && "00000001-0000-0002-0000-000300000004".equals(skull.compound("Owner").get("Id"))
                && skull.compound("Owner").raw("Properties").contains("YQ=="), "Legacy owner and skin properties were not recovered");
        skull.remove("Owner");
        skull.put("ExtraType", "HistoricalName");
        check(Phase2DecorativePayloads.project("minecraft:skull", skull, null, "1.20.1")
                && !skull.has("ExtraType") && "HistoricalName".equals(skull.compound("SkullOwner").get("Name")),
                "Historical name was not retained as a name-only profile");
        skull.put("note_block_sound", "minecraft:block.note_block.harp");
        check(!Phase2DecorativePayloads.project("minecraft:skull", skull.copy(), "1.20.1", "1.18.2")
                && Phase2DecorativePayloads.project("minecraft:skull", skull, "1.20.1", "1.20.1"), "Unsupported skull sound became active");
    }

    private static void patternIdentity() throws Exception {
        SnbtFields banner = SnbtFields.parse("{id:'minecraft:banner',Patterns:[{Pattern:'pig',Color:4}]}");
        check(!Phase2DecorativePayloads.project("minecraft:banner", banner.copy(), "1.20.1", "1.12.2")
                && Phase2DecorativePayloads.project("minecraft:banner", banner, "1.20.1", "1.18.2"), "Banner pattern availability changed");
        banner.raw("Patterns", "[{Pattern:'cre',Color:7}]");
        check(Phase2DecorativePayloads.project("minecraft:banner", banner.copy(), "1.20.1", "1.12.2")
                && !Phase2DecorativePayloads.project("minecraft:banner", banner, "1.20.1", "1.7.10"), "Banner target support changed");
    }

    private static void simpleTiles() throws Exception {
        SnbtFields comparator = SnbtFields.parse("{OutputSignal:13b}");
        check(Phase2DecorativePayloads.project("minecraft:comparator", comparator, "1.7.10", "1.20.1")
                && "13".equals(comparator.raw("OutputSignal")), "Comparator output was not written as a native integer");
        comparator.number("OutputSignal", 16);
        check(!Phase2DecorativePayloads.project("minecraft:comparator", comparator, "1.20.1", "1.7.10"),
                "Comparator accepted a non-vanilla output");
        SnbtFields bell = tile("bell");
        check(Phase2DecorativePayloads.project("minecraft:bell", bell, "1.20.1", "1.16.5")
                && !Phase2DecorativePayloads.project("minecraft:bell", bell, "1.20.1", "1.12.2"), "Bell target support changed");
    }

    private static SnbtFields tile(String key) {
        SnbtFields fields = new SnbtFields();
        fields.put("id", "minecraft:" + key);
        return fields;
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
