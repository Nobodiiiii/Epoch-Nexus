package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ShulkerPayloadsTest {
    private static final String PURPLE = "minecraft:purple_shulker_box";
    private static final String TILE = "{id:'minecraft:shulker_box',Items:[{id:'minecraft:apple',Count:2b,Slot:6b}]}";

    public static void main(String[] args) throws Exception {
        check(ShulkerPayloads.SLOTS == 27 && BlockPayloads.containerSlots(ShulkerPayloads.ID) == 27, "Box capacity changed");
        check(ShulkerPayloads.isBox(PURPLE) && ShulkerPayloads.isBox(ShulkerPayloads.ID), "Stock box identity was missed");
        check("minecraft:light_gray_shulker_box".equals(ShulkerPayloads.canonicalId("minecraft:silver_shulker_box")),
                "Legacy silver did not map to light gray");
        check(!ShulkerPayloads.isBox("other:purple_shulker_box") && !ShulkerPayloads.isBox("minecraft:dyed_shulker_box"),
                "Unknown item name was treated as a stock box");

        String plain = "Signed box";
        String legacyRaw = "{display:{Name:'Signed box'},BlockEntityTag:{CustomName:'Signed box',Items:[{Slot:6b,id:'minecraft:apple',Count:2b}]}}";
        SnbtFields dropped = SnbtFields.parse(ShulkerPayloads.captureItem(legacyRaw,"1.12.2"));
        check(plain.equals(dropped.compound("display").get("Name")), "Item title was consumed before the item codec");
        check(!dropped.compound("BlockEntityTag").has("CustomName"), "Equal stored name survived as a second authority");
        check(dropped.compound("BlockEntityTag").raw("Items").contains("Slot:6b"), "Name cleanup changed live slots");
        dropped.remove("display");
        check(!SnbtFields.parse(ShulkerPayloads.projectItem(dropped.toString(),"1.20.1")).compound("BlockEntityTag").has("CustomName"),
                "Removing the primary item name revived its old copy");

        SnbtFields historical = SnbtFields.parse(legacyRaw);
        SnbtFields display = new SnbtFields();
        display.put("Name", SignPayloads.legacyLiteral(plain));
        historical.raw("display", display.toString());
        rejectItem(historical.toString(), "1.20.1");

        String looksLikeJson = "{\"text\":\"Raw 1.12 name\"}";
        SnbtFields inner = new SnbtFields(), rawBox = new SnbtFields();
        inner.put("CustomName", looksLikeJson);
        rawBox.raw("BlockEntityTag", inner.toString());
        String portable = ShulkerPayloads.captureItem(rawBox.toString(), "1.12.2");
        check(SignPayloads.legacyLiteral(looksLikeJson).equals(SnbtFields.parse(portable).compound("BlockEntityTag").get("CustomName")),
                "Legacy literal looked like JSON and was changed");
        check(looksLikeJson.equals(SnbtFields.parse(ShulkerPayloads.projectItem(portable,"1.12.2"))
                .compound("BlockEntityTag").get("CustomName")), "Standalone name did not return as literal text");

        inner.put("CustomName", "{\"text\":\"Inner\",\"bold\":true}");
        display.put("Name", SignPayloads.legacyLiteral(inner.get("CustomName")));
        rawBox.raw("display", display.toString());
        rawBox.raw("BlockEntityTag",inner.toString());
        check(rawBox.toString().equals(ShulkerPayloads.canonicalItem(rawBox.toString())), "Distinct names were lost during capture");
        rejectItem(rawBox.toString(), "1.20.1");
        rawBox.remove("display");
        rejectItem(rawBox.toString(), "1.12.2");

        BlockPayloads.Pair colored = BlockPayloads.convert(state("minecraft:silver_shulker_box"),TILE,"1.20.1");
        check(!colored.rejected && "minecraft:light_gray_shulker_box".equals(SnbtFields.parse(colored.state).get("Name")),
                "Old gray box could not map to the matching color");
        check("north".equals(SnbtFields.parse(colored.state).compound("Properties").get("facing")), "Color mapping changed facing");
        check(BlockPayloads.convert(state(ShulkerPayloads.ID),TILE,"1.12.2").rejected,"Undyed was mapped to a dyed 1.12 box");
        check(BlockPayloads.convert(state(PURPLE),TILE,"1.7.10").rejected,"A colored box became native on 1.7");
        check(BlockPayloads.convert(state(PURPLE),"{id:'minecraft:chest'}","1.20.1").rejected,"Mismatched tile was accepted");
        check(BlockPayloads.cachedBlockEntityRequiresValidation(ShulkerPayloads.ID,false,"","1.12.2"),"Native box bypassed loot and slot validation");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block",false,state(PURPLE),"1.20.1"),"Parked box could not retry");
    }

    private static String state(String id) { return "{Name:'" + id + "',Properties:{facing:'north'}}"; }

    private static void rejectItem(String tag,String target) throws IOException {
        try {
            ShulkerPayloads.projectItem(tag,target);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Ambiguous shulker name activated in " + target);
    }

    private static void check(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
    }
}
