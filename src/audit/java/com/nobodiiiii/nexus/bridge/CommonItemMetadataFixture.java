package com.nobodiiiii.nexus.bridge;

/** Native adapters use the same item inputs and compare both native and portable readback. */
public final class CommonItemMetadataFixture {
    private CommonItemMetadataFixture() {}

    @FunctionalInterface
    public interface RoundTrip {
        Result run(String source, String clearedTag, int newCount) throws Exception;
    }

    public static final class Result {
        final SnbtFields nativeTag, portable;
        final boolean archived;

        public Result(String originalNativeTag, String portable, boolean archived) throws Exception {
            this.nativeTag = SnbtFields.parse(originalNativeTag);
            this.portable = SnbtFields.parse(portable);
            this.archived = archived;
        }
    }

    public static void verify(String version, RoundTrip adapter) throws Exception {
        boolean v17 = "1.7.10".equals(version);
        boolean legacy = v17 || "1.12.2".equals(version);
        String explosion = "{Type:4b,Colors:[I;1193046,11259375],FadeColors:[I;6636321],Flicker:1b,Trail:1b}";
        Result rocket = live(adapter, "minecraft:firework_rocket", "{Fireworks:{Flight:2b,Explosions:[" + explosion + "]}}",
                "Fireworks");
        SnbtFields firework = rocket.nativeTag.compound("Fireworks");
        check("2b".equalsIgnoreCase(firework.raw("Flight")), "Native rocket flight changed");
        verifyExplosion(first(firework, "Explosions"));
        check(!rocket.portable.compound("tag").has("Fireworks"), "Cleared rocket effects were restored");
        verifyExplosion(live(adapter, "minecraft:firework_star", "{Explosion:" + explosion + "}", "").nativeTag.compound("Explosion"));

        String owner = "{SkullOwner:{Name:'NexusFixture',Id:[I;1,2,3,4],Properties:{textures:[{Value:'YQ=='}]}}}";
        Result head = live(adapter, "minecraft:player_head", owner, "");
        SnbtFields profile = head.nativeTag.compound("SkullOwner");
        check("NexusFixture".equals(profile.get("Name"))
                && "YQ==".equals(first(profile.compound("Properties"), "textures").get("Value")), "Native skull profile changed");
        if (legacy) check("00000001-0000-0002-0000-000300000004".equals(profile.get("Id")), "Native skull UUID must be a string");
        else check("[I;1,2,3,4]".equals(compact(profile.raw("Id"))), "Native skull UUID must be four ints");
        check("[I;1,2,3,4]".equals(compact(head.portable.compound("tag").compound("SkullOwner").raw("Id"))),
                "Canonical skull UUID changed");

        String banner = "{BlockEntityTag:{Base:14,Patterns:[{Pattern:'cre',Color:0}]}}";
        if (v17) archive(adapter, "minecraft:red_banner", banner, "BlockEntityTag");
        else {
            for (String id : new String[] {"minecraft:red_banner", "minecraft:shield"}) {
                Result item = live(adapter, id, banner, "");
                SnbtFields patterns = item.nativeTag.compound("BlockEntityTag");
                check(patterns.integer("Base", -1) == (legacy ? 1 : 14)
                        && first(patterns, "Patterns").integer("Color", -1) == (legacy ? 15 : 0), "Native banner colors changed");
                check(item.portable.compound("tag").compound("BlockEntityTag").integer("Base", -1) == 14,
                        "Portable banner color did not return to canonical form");
            }
            if (legacy) archive(adapter, "minecraft:red_banner", "{BlockEntityTag:{Patterns:[{Pattern:'pig',Color:2}]}}", "BlockEntityTag");
        }

        String named = "{AttributeModifiers:[{AttributeName:'minecraft:generic.attack_damage',Name:'NexusFixture',"
                + "Operation:0,Amount:1.25d,UUID:[I;1,2,3,4]}]}";
        Result tool = live(adapter, "minecraft:iron_sword", named, "AttributeModifiers");
        SnbtFields modifier = first(tool.nativeTag, "AttributeModifiers");
        check((legacy ? "generic.attackDamage" : "minecraft:generic.attack_damage").equals(modifier.get("AttributeName"))
                && "1.25d".equalsIgnoreCase(modifier.raw("Amount")), "Native item attribute alias or amount changed");
        if (legacy) check("4294967298L".equalsIgnoreCase(modifier.raw("UUIDMost"))
                && "12884901892L".equalsIgnoreCase(modifier.raw("UUIDLeast")), "Native legacy modifier UUID changed");
        else check("[I;1,2,3,4]".equals(compact(modifier.raw("UUID"))), "Native modern modifier UUID changed");
        check(!tool.portable.compound("tag").has("AttributeModifiers"), "Cleared modifiers were restored");
        String slotted = named.replace("Operation:", "Slot:'offhand',Operation:");
        if (v17) archive(adapter, "minecraft:iron_sword", slotted, "AttributeModifiers");
        else check("offhand".equals(first(live(adapter, "minecraft:iron_sword", slotted, "").nativeTag, "AttributeModifiers").get("Slot")),
                    "Native item slot condition changed");

        Result restrictions = live(adapter, "minecraft:iron_pickaxe",
                "{CanDestroy:['minecraft:grass_block'],CanPlaceOn:['minecraft:stone']}", "");
        check(firstString(restrictions.nativeTag, "CanDestroy").equals(legacy ? "minecraft:grass" : "minecraft:grass_block")
                && firstString(restrictions.nativeTag, "CanPlaceOn").equals("minecraft:stone"), "Native adventure block identity changed");
        archive(adapter, "minecraft:iron_pickaxe", "{CanPlaceOn:['missing:test_block']}", "CanPlaceOn");
        String trim = "{Trim:{material:'minecraft:iron',pattern:'minecraft:sentry'}}";
        if (!"1.20.1".equals(version)) archive(adapter, "minecraft:diamond_chestplate", trim, "Trim");
        else live(adapter, "minecraft:diamond_chestplate", trim, "");
        String charge = "{Charged:1b,ChargedProjectiles:[{id:'minecraft:arrow',Count:1b}]}";
        String bucket = "{BucketVariantTag:0}";
        if (legacy) {
            archive(adapter, "minecraft:crossbow", charge, "ChargedProjectiles");
            archive(adapter, "minecraft:tropical_fish_bucket", bucket, "BucketVariantTag");
        } else {
            live(adapter, "minecraft:crossbow", charge, "");
            live(adapter, "minecraft:tropical_fish_bucket", bucket, "");
        }
        System.out.println("PASS " + version + " common item metadata, native types, edits and intact stack envelopes");
    }

    private static Result live(RoundTrip adapter, String id, String metadata, String clear) throws Exception {
        Result result = adapter.run(stack(id, metadata), clear, 1);
        check(!result.archived && id.equals(result.portable.get("id")), "Expected native round-trip for " + id);
        return result;
    }

    private static void archive(RoundTrip adapter, String id, String metadata, String field) throws Exception {
        Result result = adapter.run(stack(id, metadata), "", 2);
        check(result.archived && id.equals(result.portable.get("id")) && result.portable.integer("Count", 0) == 2
                && result.portable.compound("tag").has(field), "Archived field or live envelope count lost for " + id);
    }

    private static String stack(String id, String tag) { return "{id:'" + id + "',Count:1b,tag:" + tag + "}"; }

    private static SnbtFields first(SnbtFields tag, String key) throws Exception {
        return SnbtFields.parse(SnbtFields.list(tag.raw(key)).get(0));
    }

    private static String firstString(SnbtFields tag, String key) throws Exception {
        return SnbtFields.parse("{value:" + SnbtFields.list(tag.raw(key)).get(0) + "}").get("value");
    }

    private static void verifyExplosion(SnbtFields explosion) {
        check("4b".equalsIgnoreCase(explosion.raw("Type")) && "1b".equalsIgnoreCase(explosion.raw("Flicker"))
                && "1b".equalsIgnoreCase(explosion.raw("Trail")) && "[I;1193046,11259375]".equals(compact(explosion.raw("Colors")))
                && "[I;6636321]".equals(compact(explosion.raw("FadeColors"))), "Native firework explosion changed");
    }

    private static String compact(String value) { return value == null ? null : value.replaceAll("\\s+", ""); }

    private static void check(boolean pass, String message) { if (!pass) throw new AssertionError(message); }
}
