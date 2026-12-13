package com.nobodiiiii.nexus.bridge;

public final class ActorProjectilesTest {
    private static final String OLD_BOUNDARY = "xTile:-1,yTile:-1,zTile:-1,inTile:'minecraft:air',inGround:0b";
    private static final String POTION = "minecraft:potion";
    private static final String ARROW = "minecraft:arrow";
    private static final String CLOUD = "minecraft:area_effect_cloud";

    public static void main(String[] args) throws Exception {
        thrownPotions();
        arrowFields();
        cloudFields();
        shotState();
    }

    private static void thrownPotions() throws Exception {
        String legacy = "{" + OLD_BOUNDARY + ",shake:0b,ownerName:'',Potion:{id:'minecraft:splash_potion',Count:1b,"
                + "Damage:0s,tag:{Potion:'water',display:{Name:'\"native literal\"'},"
                + "CustomPotionEffects:[{Id:1b,Duration:40}]}}}";
        ActorNbt forward = view(POTION, "1.12.2", "1.20.1", legacy);
        SnbtFields nativeInput = SnbtFields.parse(forward.input());
        check(!nativeInput.has("Potion") && !nativeInput.has("xTile") && !nativeInput.has("ownerName"),
                "Obsolete throwable fields survived translation");
        check(nativeInput.integer("HasBeenShot", 0) == 1, "Importing a legacy flight would emit a new shot event");
        SnbtFields projectedItem = SnbtFields.parse(forward.item);
        SnbtFields tag = projectedItem.compound("tag");
        check(!projectedItem.has("Damage") && "minecraft:water".equals(tag.get("Potion"))
                && tag.compound("display").get("Name").equals("{\"text\":\"\\\"native literal\\\"\"}")
                && tag.raw("CustomPotionEffects").contains("minecraft:speed"), "Historical potion item changed");

        ActorNbt implicit = view(POTION, "1.20.1", "1.12.2", "{LeftOwner:1b}");
        SnbtFields target = SnbtFields.parse(implicit.input());
        check("minecraft:splash_potion".equals(SnbtFields.parse(implicit.item).get("id"))
                && "-1".equals(target.raw("xTile")) && "minecraft:air".equals(target.get("inTile")),
                "Implicit default splash item or unbound legacy tile lost");
        rejected(POTION, "1.20.1", "1.12.2", "{Owner:[I;0,0,0,42]}");
        rejected(POTION, "1.12.2", "1.20.1", legacy.replace("ownerName:''", "ownerName:'Player'"));
        rejected(POTION, "1.12.2", "1.7.10", legacy.replace("ownerName:''",
                "ownerName:'b3f958b9-2dc0-42a1-b128-67bed1e1dd95'"));
        rejected(POTION, "1.12.2", "1.7.10", legacy.replace("ownerName:''", "ownerName:'Player'"));
        rejected(POTION, "1.20.1", "1.12.2", "{Item:{id:'epoch_nexus:unavailable_item',Count:1b}}");
        rejected(POTION, "1.20.1", "1.7.10", "{NoGravity:1b}");
    }

    private static void arrowFields() throws Exception {
        String poison = "{Id:19b,Amplifier:1b,Duration:81}", speed = "{Id:1b,Duration:21}";
        String legacy = "{" + OLD_BOUNDARY + ",life:0s,Color:4616530,CustomPotionEffects:[" + poison + ',' + speed + "]}";
        ActorNbt forward = view(ARROW, "1.12.2", "1.20.1", legacy);
        SnbtFields wanted = SnbtFields.parse(forward.input());
        check(!wanted.has("inTile") && wanted.raw("CustomPotionEffects").contains("minecraft:poison")
                && wanted.integer("Color", -1) == 4616530, "Legacy tipped arrow did not keep its effects and color");
        SnbtFields actual = wanted.copy();
        java.util.List<String> entries = SnbtFields.list(wanted.raw("CustomPotionEffects"));
        actual.raw("CustomPotionEffects", "[" + entries.get(1) + ',' + entries.get(0) + "]");
        SnbtFields reordered = SnbtFields.parse(forward.expected(wanted.toString(), actual.toString()));
        check(reordered.raw("CustomPotionEffects").equals(actual.raw("CustomPotionEffects")),
                "Arrow effect set order did not align");
        SnbtFields plain = SnbtFields.parse(view(ARROW, "1.20.1", "1.7.10", "{PickupDelay:0s,"
                + "PierceLevel:0b,ShotFromCrossbow:0b,SoundEvent:'minecraft:entity.arrow.hit',crit:0b}").input());
        check("-1s".equals(plain.raw("xTile")) && "0b".equals(plain.raw("inTile")) && !plain.has("crit"),
                "Modern plain arrow did not produce the old tile defaults");
        rejected(ARROW, "1.12.2", "1.7.10", legacy);
        rejected(ARROW, "1.20.1", "1.12.2", "{PierceLevel:1b}");
        rejected(ARROW, "1.20.1", "1.12.2", "{inGround:1b,inBlockState:{Name:'minecraft:stone'}}");
        rejected(ARROW, "1.12.2", "1.20.1", "{xTile:12,yTile:3,zTile:4,inTile:'minecraft:stone'}");
    }

    private static void cloudFields() throws Exception {
        String legacy = "{Particle:'mobSpell',ParticleParam1:0,ParticleParam2:0,OwnerUUIDMost:-4294967295L,"
                + "OwnerUUIDLeast:4294967298L,Radius:1.5f,Age:63,Duration:101,Effects:[{Id:1b,Duration:37}]}";
        ActorNbt forward = view(CLOUD, "1.12.2", "1.20.1", legacy);
        SnbtFields nativeInput = SnbtFields.parse(forward.input());
        check("[I;-1,1,1,2]".equals(nativeInput.raw("Owner")) && !nativeInput.has("OwnerUUIDMost")
                && "minecraft:entity_effect".equals(nativeInput.get("Particle"))
                && nativeInput.raw("Effects").contains("minecraft:speed"), "Cloud UUID, particles or effects changed");
        nativeInput.raw("Age", "72");
        nativeInput.raw("Radius", "0.5f");
        nativeInput.remove("Effects");
        SnbtFields returned = SnbtFields.parse(view(CLOUD, "1.20.1", "1.12.2", nativeInput.toString()).input());
        check("-4294967295L".equals(returned.raw("OwnerUUIDMost")) && "4294967298L".equals(returned.raw("OwnerUUIDLeast"))
                && "mobSpell".equals(returned.get("Particle")) && !returned.has("Effects")
                && returned.integer("Age", 0) == 72 && "0.5f".equals(returned.raw("Radius")), "Old cloud state overwrote live edits");
        rejected(CLOUD, "1.12.2", "1.20.1", legacy.replace("mobSpell", "footstep"));
        rejected(CLOUD, "1.20.1", "1.7.10", nativeInput.toString());
        rejected(CLOUD, "1.20.1", "1.12.2", "{Particle:'minecraft:dust 0.5 0.5 0.5 1'}");
    }

    private static void shotState() throws Exception {
        ActorNbt down = view(ARROW, "1.20.1", "1.12.2", "{HasBeenShot:1b,LeftOwner:1b}");
        SnbtFields nativeOld = SnbtFields.parse(down.input());
        check(!nativeOld.has("HasBeenShot"), "Old game received an inert native flag");
        SnbtFields forge = new SnbtFields();
        forge.put(ActorNbt.CARRY, down.remainder());
        nativeOld.raw("ForgeData", forge.toString());
        ActorNbt restored = view(ARROW, "1.12.2", "1.18.2", nativeOld.toString());
        check(SnbtFields.parse(restored.input()).integer("HasBeenShot", 0) == 1 && restored.remainder() == null,
                "Archived shot state was not restored in another compatible version or remained stale");
        SnbtFields live = SnbtFields.parse(restored.input());
        live.raw("HasBeenShot", "0b");
        live.raw("ForgeData", forge.toString());
        ActorNbt edited = view(ARROW, "1.18.2", "1.20.1", live.toString());
        check(SnbtFields.parse(edited.input()).integer("HasBeenShot", 1) == 0 && edited.remainder() == null,
                "Archived shot flag overwrote live data");
    }

    private static ActorNbt view(String type, String source, String target, String payload) throws Exception {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = type;
        actor.version = source;
        actor.payload = payload;
        return new ActorNbt(actor, target);
    }

    private static void rejected(String type, String source, String target, String payload) throws Exception {
        try {
            view(type, source, target, payload);
        } catch (java.io.IOException | IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unsupported actor became live in " + target + ": " + payload);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
