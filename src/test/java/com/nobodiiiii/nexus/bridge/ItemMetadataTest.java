package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;

public final class ItemMetadataTest {
    public static void main(String[] args) throws Exception {
        String literal = "{\"text\":\"旧名\",\"bold\":true}";
        SnbtFields tag = SnbtFields.parse("{display:{Lore:['日志']},ench:[{id:16s,lvl:3s}],"
                + "StoredEnchantments:[{id:62s,lvl:1s}],Other:[L;4294967297L]}");
        SnbtFields display = tag.compound("display");
        display.put("Name", literal);
        tag.raw("display", display.toString());
        String portable = ItemMetadata.captureLegacy(tag.toString(), "1.7.10");
        SnbtFields modern = SnbtFields.parse(ItemMetadata.project(portable, "1.20.1"));
        check(!modern.has("ench") && modern.raw("Enchantments").contains("minecraft:sharpness")
                && modern.raw("StoredEnchantments").contains("minecraft:lure"), "Modern enchantment identity changed");
        check("[L;4294967297L]".equals(modern.raw("Other")), "Opaque tag did not survive");
        for (String target : Arrays.asList("1.7.10", "1.12.2")) {
            SnbtFields old = SnbtFields.parse(ItemMetadata.project(portable, target));
            check(literal.equals(old.compound("display").get("Name")), "JSON-shaped literal was interpreted as a component");
            check(!old.has("Enchantments") && one(old, "ench").integer("id", -1) == 16
                    && one(old, "StoredEnchantments").integer("id", -1) == 62, "Numeric enchantment identity changed");
            old.remove("ench");
            old.remove("display");
            SnbtFields edited = SnbtFields.parse(ItemMetadata.captureLegacy(old.toString(), target));
            check(!edited.has("Enchantments") && !edited.has("ench") && !edited.has("display"),
                    "Deleted applied enchantments or name were restored from an old format");
        }

        String sweeping = "{ench:[{id:22s,lvl:2s}]}";
        check(ItemMetadata.captureLegacy(sweeping, "1.12.2").contains("minecraft:sweeping"),
                "Native numeric sweeping enchantment has the wrong registry name");
        rejected(sweeping, "1.20.1");
        check(one(SnbtFields.parse(ItemMetadata.project(
                "{StoredEnchantments:[{id:'minecraft:mending',lvl:1s}]}", "1.12.2")),
                "StoredEnchantments").integer("id", -1) == 70, "Mending was not available in 1.12.2");
        rejected("{StoredEnchantments:[{id:'minecraft:mending',lvl:1s}]}", "1.7.10");
        rejected("{ench:[{id:254s,lvl:1s}]}", "1.20.1");
        rejected("{ench:[{id:16s,lvl:2s}],Enchantments:[{id:'minecraft:sharpness',lvl:3s}]}", "1.7.10");
        rejected("{display:{Name:'ordinary historical string'}}", "1.20.1");
        rejected("{display:{Name:'{\"text\":\"styled\",\"bold\":true}'}}", "1.12.2");
        check("literal".equals(SnbtFields.parse(ItemMetadata.project(
                "{display:{Name:'\"literal\"'}}", "1.7.10")).compound("display").get("Name")),
                "Valid modern primitive name did not project to legacy text");

        char[] chars = new char[65535];
        Arrays.fill(chars, 'a');
        String boundary = new String(chars);
        String large = ItemMetadata.captureLegacy("{display:{Name:" + SnbtFields.quote(boundary) + "}}", "1.7.10");
        rejected(large, "1.20.1");
        check(boundary.equals(SnbtFields.parse(ItemMetadata.project(large, "1.7.10")).compound("display").get("Name")),
                "A legal long legacy name did not recover at its source");

        commonMetadata();
    }

    private static void commonMetadata() throws Exception {
        String old = "{SkullOwner:{Id:'00000001-0000-0002-0000-000300000004',Name:'Example',"
                + "Properties:{textures:[{Value:'YQ==',Signature:'signature'}]}},"
                + "BlockEntityTag:{Base:1,Patterns:[{Color:15,Pattern:'cre'}]},"
                + "AttributeModifiers:[{AttributeName:'generic.attackDamage',Name:'example',Operation:0,Amount:2.5d,"
                + "UUIDMost:4294967298L,UUIDLeast:12884901892L}],CanDestroy:['minecraft:grass'],"
                + "CanPlaceOn:['minecraft:stone'],Fireworks:{Flight:2b,Explosions:[{Type:4b,Colors:[I;1,2,3],"
                + "FadeColors:[I;4],Flicker:1b,Trail:1b}]}}";
        String portable = ItemMetadata.captureLegacy(old, "1.12.2", "minecraft:shield");
        SnbtFields modern = verifiedProject(portable, "1.20.1");
        check("[I;1,2,3,4]".equals(modern.compound("SkullOwner").raw("Id"))
                && "signature".equals(one(modern.compound("SkullOwner").compound("Properties"), "textures").get("Signature")),
                "Skull UUID or skin properties were lost");
        check(modern.compound("BlockEntityTag").integer("Base", -1) == 14
                && one(modern.compound("BlockEntityTag"), "Patterns").integer("Color", -1) == 0,
                "Banner base and pattern colors did not use modern dye order");
        SnbtFields modifier = one(modern, "AttributeModifiers");
        check("minecraft:generic.attack_damage".equals(modifier.get("AttributeName"))
                && "[I;1,2,3,4]".equals(modifier.raw("UUID")) && !modifier.has("UUIDMost"), "Modifier identity was lost");
        check(modern.raw("CanDestroy").contains("minecraft:grass_block")
                && modern.raw("CanPlaceOn").contains("minecraft:stone"), "Adventure predicate matched a different block");
        SnbtFields oldAgain = verifiedProject(modern.toString(), "1.12.2");
        check(oldAgain.compound("SkullOwner").get("Id").equals("00000001-0000-0002-0000-000300000004")
                && oldAgain.compound("BlockEntityTag").integer("Base", -1) == 1
                && one(oldAgain, "AttributeModifiers").raw("UUIDMost").equals("4294967298L")
                && oldAgain.raw("CanDestroy").contains("minecraft:grass\"")
                && oldAgain.raw("Fireworks").equals(modern.raw("Fireworks")), "Common fields did not round-trip to legacy");
        check("Example".equals(verifiedProject("{SkullOwner:'Example'}", "1.20.1").compound("SkullOwner").get("Name")),
                "Legacy string skull owner did not become a named profile");
        for (String unsupported : Arrays.asList("{Trim:{material:'minecraft:iron',pattern:'minecraft:sentry'}}",
                "{ChargedProjectiles:[{id:'minecraft:arrow',Count:1b}]}", "{BucketVariantTag:0}",
                "{BlockEntityTag:{Patterns:[{Pattern:'pig',Color:4}]}}", "{CanDestroy:['#minecraft:wool']}",
                "{CanPlaceOn:['missing:blocked']}", "{Explosion:{Type:5b,Colors:[I;1]}}",
                "{AttributeModifiers:[{AttributeName:'minecraft:generic.attack_speed',Name:'speed',Operation:0,"
                        + "Amount:2d,UUID:[I;1,2,3,4],Slot:'body'}]}")) {
            try {
                verifiedProject(unsupported, "1.12.2");
                throw new AssertionError("Unsupported fields became native: " + unsupported);
            } catch (IllegalArgumentException archived) {
                // The adapter keeps the source in its item envelope.
            }
        }
    }

    private static SnbtFields verifiedProject(String raw, String version) throws Exception {
        return SnbtFields.parse(ItemMetadata.project(raw, version, "minecraft:shield",
                block -> Arrays.asList("minecraft:stone", "minecraft:grass", "minecraft:grass_block").contains(block),
                attr -> Arrays.asList("generic.attackDamage", "minecraft:generic.attack_damage").contains(attr)));
    }

    private static SnbtFields one(SnbtFields tag, String field) throws Exception {
        return SnbtFields.parse(SnbtFields.list(tag.raw(field)).get(0));
    }

    private static void rejected(String raw, String target) throws Exception {
        try {
            ItemMetadata.project(raw, target);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unrepresentable metadata became native in " + target);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
