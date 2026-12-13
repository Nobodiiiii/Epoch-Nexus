package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ActorVillagerPersistenceTest {
    private static final String PROFILE = "VillagerData:{type:'minecraft:plains',profession:'minecraft:farmer',level:2},"
            + "Xp:32,RestocksToday:1,Brain:{memories:{}}";
    private static final String OFFERS = "Offers:{Recipes:[{buy:{id:'minecraft:carrot',Count:3b},"
            + "sell:{id:'minecraft:emerald',Count:1b},uses:2,maxUses:10,priceMultiplier:0.05f}]}";

    public static void main(String[] args) throws Exception {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = "minecraft:villager";
        actor.version = "1.20.1";
        actor.payload = "{" + PROFILE + "," + OFFERS + "}";
        ActorNbt.captureItems(actor, (stack, allowUnavailable) -> stack.replace("minecraft:carrot", "minecraft:potato"));
        check(actor.portableItems != null && actor.payload.contains("minecraft:carrot"), "Capture rewrote the native source trade");
        SnbtFields projected = SnbtFields.parse(new ActorNbt(actor, "1.16.5", null, (stack, allowUnavailable) -> {
            check(!allowUnavailable, "An envelope is legal in a villager trade");
            return stack;
        }).input());
        check(projected.compound("Offers").raw("Recipes").contains("minecraft:potato") && projected.has("Brain"),
                "Portable trade or the unchanged source memories were lost");

        actor.payload = actor.payload.replace("Count:3b", "Count:6b");
        SnbtFields edited = SnbtFields.parse(new ActorNbt(actor, "1.18.2", null, (stack, allowUnavailable) -> stack).input());
        SnbtFields buy = SnbtFields.parse(SnbtFields.list(edited.compound("Offers").raw("Recipes")).get(0)).compound("buy");
        check(buy.integer("Count", 0) == 6 && "minecraft:carrot".equals(buy.get("id")),
                "An old sidecar replaced newer trade data");
        actor.payload = "{" + PROFILE + "}";
        check(!SnbtFields.parse(new ActorNbt(actor, "1.18.2", null, (stack, allowUnavailable) -> stack).input()).has("Offers"),
                "Removed village offers returned from old source data");

        for (String old : new String[]{"1.7.10", "1.12.2"}) {
            actor.version="1.20.1";actor.payload="{"+PROFILE+","+OFFERS+"}";
            ActorNbt.captureItems(actor,(stack,allowUnavailable)->stack);
            ActorNbt downgrade=new ActorNbt(actor,old,null,(stack,allowUnavailable)->stack);
            SnbtFields nativeState=SnbtFields.parse(downgrade.input());
            check(nativeState.integer("Profession",-1)==0 && !nativeState.has("Brain"),"Invalid legacy profile");
            SnbtFields forge=nativeState.compound("ForgeData");
            forge.put(ActorNbt.CARRY,downgrade.remainder());
            nativeState.raw("ForgeData",forge.toString());
            actor.version=old;actor.type=old.equals("1.7.10")?"Villager":"minecraft:villager";
            actor.payload=nativeState.toString();
            ActorNbt.captureItems(actor,(stack,allowUnavailable)->stack);
            String returned=new ActorNbt(actor,"1.20.1",null,(stack,allowUnavailable)->stack).input();
            check(returned.contains("0.05f") && returned.contains("Brain"),"Archived economics or brain failed to return");
            actor.payload=actor.payload.replace("\"uses\":2","\"uses\":3");
            ActorNbt.captureItems(actor,(stack,allowUnavailable)->stack);
            SnbtFields editedOffer=SnbtFields.parse(new ActorNbt(actor,"1.20.1",null,(stack,allowUnavailable)->stack).input());
            String recipes=editedOffer.compound("Offers").raw("Recipes");
            check(!recipes.contains("0.05f") && recipes.contains("\"uses\":3"),"A completed legacy trade regained obsolete economics");
        }
        actor.version="1.20.1";actor.type="minecraft:villager";
        actor.payload="{"+PROFILE.replace("minecraft:farmer","minecraft:mason")+"}";
        try {
            new ActorNbt(actor,"1.12.2");
            throw new AssertionError("An unavailable profession was active");
        } catch(IOException retained) { }

    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
