package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class DamagingProjectilePayloadTest {
    private static final String PHYSICS = "Motion:[0.25d,-0.5d,1.25d],power:[0.05d,0.0d,-0.02d]";
    private static final String LEGACY = "direction:[0.25d,-0.5d,1.25d],life:91";
    private static final String FIREBALL = "minecraft:fireball";
    private static final String SMALL = "minecraft:small_fireball";
    private static final String SKULL = "minecraft:wither_skull";
    private static final String ITEM = "{id:'minecraft:blaze_powder',Count:1b,tag:{CustomModelData:23}}";
    private static final String DIRECTIONS = "direction:[0.25d,-0.5d,1.25d]";
    private static final String AIR = "inGround:0b,xTile:-1s,yTile:-1s,zTile:-1s,inTile:0b";
    private static final String OLDEST_STATE = "{OwnerKnown:1b,Power:[0.05d,0.0d,-0.02d],TicksInAir:45,TicksAlive:230}";

    public static void main(String[] args) throws Exception {
        for (int power : new int[]{-128, 0, 1, 127}) {
            WorldObjects.Actor old = actor(FIREBALL, "1.16.5", "ExplosionPower:" + power, null);
            ActorNbt modern = new ActorNbt(old, "1.20.1");
            SnbtFields tag = SnbtFields.parse(modern.input());
            check(tag.raw("ExplosionPower").equals(power + "b") && tag.raw("HasBeenShot").equals("1b"),
                    "Signed strength or existing launch history changed");
            ActorNbt restored = new ActorNbt(recaptured(old, "1.20.1", modern), "1.16.5");
            check(SnbtFields.parse(restored.input()).raw("ExplosionPower").equals(Integer.toString(power)),
                    "The returning native INT lost its exact value");
        }
        WorldObjects.Actor overflow = actor(FIREBALL, "1.16.5", "ExplosionPower:200", null);
        rejects(overflow, "1.20.1");
        WorldObjects.Actor live = actor(FIREBALL, "1.20.1", "HasBeenShot:1b,ExplosionPower:-56b",
                "{OwnerKnown:1b,LeftOwner:0b,HasBeenShot:1b,ExplosionPower:200}");
        check(SnbtFields.parse(new ActorNbt(live, "1.16.5").input()).raw("ExplosionPower").equals("200"),
                "The live integer was lost to byte serialization");
        rejects(live, "1.18.2");
        live.fireballState = live.fireballState.replace("200", "201");
        rejects(live, "1.16.5");

        for (String type : new String[]{FIREBALL, SMALL}) {
            WorldObjects.Actor newItem = actor(type, "1.20.1", "HasBeenShot:1b,Item:" + ITEM, null);
            ActorNbt old = new ActorNbt(newItem, "1.12.2");
            check(!SnbtFields.parse(old.input()).has("Item"), "Legacy reader received a render field it does not own");
            ActorNbt roundTrip = new ActorNbt(recaptured(newItem, "1.12.2", old), "1.18.2");
            check(SnbtFields.parse(SnbtFields.parse(roundTrip.input()).raw("Item")).compound("tag").integer("CustomModelData", 0) == 23
                    && roundTrip.remainder() == null, "The old display archive was lost or survived restoration");
            WorldObjects.Actor edited = recaptured(newItem, "1.18.2", roundTrip);
            SnbtFields noItem = SnbtFields.parse(edited.payload);
            noItem.remove("Item");
            edited.payload = noItem.toString();
            ActorNbt oldAgain = new ActorNbt(edited, "1.12.2");
            check(!SnbtFields.parse(new ActorNbt(recaptured(edited, "1.12.2", oldAgain), "1.20.1").input()).has("Item"),
                    "An intentionally cleared render item reappeared");
        }
        WorldObjects.Actor knownLegacy = actor(FIREBALL, "1.12.2", LEGACY + ",ExplosionPower:1",
                "{OwnerKnown:1b,Owner:'00000001-0000-0002-0000-000300000004',TicksInAir:37,Life:91}");
        SnbtFields legacyReturn = SnbtFields.parse(new ActorNbt(knownLegacy, "1.20.1").input());
        check(legacyReturn.raw("Owner").equals("[I;1,2,3,4]") && legacyReturn.raw("LeftOwner").equals("1b"),
                "A known older owner or completed collision grace was lost");
        knownLegacy.fireballState = null;
        rejects(knownLegacy, "1.20.1");
        WorldObjects.Actor unlaunched = actor(SMALL, "1.18.2", "HasBeenShot:0b", null);
        rejects(unlaunched, "1.16.5");
        rejects(unlaunched, "1.7.10");
        rejects(actor(SKULL, "1.16.5", "", null), "1.20.1");
        rejects(actor(SKULL, "1.18.2", "HasBeenShot:1b", null), "1.18.2");
        verifyOldestFlight();
        verifySkullIdentity();
    }

    private static void verifyOldestFlight() throws Exception {
        WorldObjects.Actor current = oldest(FIREBALL,AIR + ",ExplosionPower:3",OLDEST_STATE);
        for (String version : new String[]{"1.12.2", "1.20.1", "1.16.5", "1.7.10"}) {
            ActorNbt projected = new ActorNbt(current,version);
            current = recaptured(current,version,projected);
            SnbtFields payload = SnbtFields.parse(projected.input());
            SnbtFields flight = SnbtFields.parse(projected.fireballState);
            if (version.equals("1.7.10")) {
                check(!payload.has("power") && flight.raw("Power").equals("[0.05d,0.0d,-0.02d]")
                        && flight.integer("TicksAlive",0) == 230 && payload.raw("inTile").equals("0b"),
                        "1.7.10 acceleration, lifetime or tile changed after a return");
            } else check(payload.raw("power").equals("[0.05d,0.0d,-0.02d]") && !payload.has("inTile"),
                    "1.7.10 flight fields were conflated with the embedded block");
        }

        WorldObjects.Actor fullTile = oldest(SMALL,"inGround:1b,xTile:1s,yTile:65s,zTile:3s,inTile:1b",
                OLDEST_STATE.replace("}",",Tile:{X:65537,Y:65,Z:3,Block:1}}"));
        SnbtFields exact = SnbtFields.parse(new ActorNbt(fullTile,"1.7.10").fireballState);
        check(exact.compound("Tile").integer("X",0) == 65537 && exact.integer("TicksAlive",0) == 230,
                "Embedded coordinate was limited to the old disk width");
        rejects(fullTile,"1.12.2");
        fullTile.fireballState = fullTile.fireballState.replace("65537","65538");
        rejects(fullTile,"1.7.10");
        rejects(oldest(SMALL,AIR,null),"1.7.10");
        rejects(oldest(SMALL,AIR,null),"1.12.2");
        WorldObjects.Actor grace = oldest(SMALL,AIR,OLDEST_STATE.replace("45", "17").replace("}",
                ",Owner:'00000001-0000-0002-0000-000300000004'}"));
        check(SnbtFields.parse(new ActorNbt(grace,"1.12.2").fireballState).integer("TicksInAir",-1) == 17,
                "The matching legacy grace was blocked");
        rejects(grace,"1.16.5");

        WorldObjects.Actor customLife = actor(SMALL,"1.12.2",LEGACY,"{OwnerKnown:1b,Life:91,TicksInAir:45}");
        ActorNbt older = new ActorNbt(customLife,"1.7.10");
        ActorNbt lifeReturn = new ActorNbt(recaptured(customLife,"1.7.10",older),"1.12.2");
        check(SnbtFields.parse(lifeReturn.input()).integer("life",-1) == 91, "1.7.10 confused the newer inert life field with its own timer");

        WorldObjects.Actor unowned = actor(SMALL,"1.20.1","HasBeenShot:1b,LeftOwner:1b",null);
        WorldObjects.Actor nativeOld = recaptured(unowned,"1.7.10",new ActorNbt(unowned,"1.7.10"));
        SnbtFields live = SnbtFields.parse(nativeOld.fireballState);
        live.remove("LeftOwner");
        live.number("TicksInAir",4);
        nativeOld.fireballState = live.toString();
        check(SnbtFields.parse(new ActorNbt(nativeOld,"1.20.1").input()).integer("LeftOwner",0) == 1,
                "An ownerless legacy timer overwrote the newer separation state");
    }

    private static void verifySkullIdentity() throws Exception {
        for (int dangerous : new int[]{0,1}) {
            int base = 1-dangerous;
            WorldObjects.Actor current = actor(SKULL,"1.20.1","HasBeenShot:1b,Invulnerable:" + base + "b",
                    "{OwnerKnown:1b,HasBeenShot:1b,LeftOwner:1b,Dangerous:" + dangerous + "b}");
            current.payload = current.payload.replace("HasBeenShot:1b", "HasBeenShot:1b,LeftOwner:1b");
            for (String version : new String[]{"1.16.5", "1.7.10", "1.12.2", "1.18.2", "1.20.1"}) {
                ActorNbt projected = new ActorNbt(current,version);
                SnbtFields tag = SnbtFields.parse(projected.input());
                check(tag.integer("Invulnerable",-1) == base && !tag.has("Dangerous")
                        && SnbtFields.parse(projected.fireballState).integer("Dangerous",-1) == dangerous,
                        "Base invulnerability and the skull's native danger flag changed together");
                current = recaptured(current,version,projected);
            }
        }
        rejects(actor(SKULL,"1.18.2","HasBeenShot:1b","{OwnerKnown:1b,Dangerous:1}"),"1.20.1");
    }

    private static WorldObjects.Actor oldest(String type,String tile,String state) {
        WorldObjects.Actor actor = actor(type,"1.7.10",DIRECTIONS + "," + tile,state);
        actor.payload = actor.payload.replace(",power:[0.05d,0.0d,-0.02d]", "");
        return actor;
    }

    private static WorldObjects.Actor recaptured(WorldObjects.Actor original, String version, ActorNbt projected) throws Exception {
        WorldObjects.Actor copy = actor(original.type, version, "", projected.fireballState);
        SnbtFields nativeTag = SnbtFields.parse(projected.input());
        SnbtFields forge = nativeTag.compound("ForgeData");
        String remainder = projected.remainder();
        if (remainder != null) forge.put(ActorNbt.CARRY, remainder);
        nativeTag.raw("ForgeData", forge.empty() ? null : forge.toString());
        copy.payload = nativeTag.toString();
        return copy;
    }

    private static WorldObjects.Actor actor(String type, String version, String fields, String state) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.version = version;
        actor.type = type;
        actor.uuid = "2bbff46b-6329-46b2-843a-bc0bbae25fee";
        actor.payload = "{id:'" + type + "'," + PHYSICS + (fields.isEmpty() ? "" : "," + fields) + "}";
        actor.fireballState = state;
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor, String target) throws Exception {
        try { new ActorNbt(actor, target); }
        catch (IOException expected) { return; }
        throw new AssertionError("Unverified projectile was activated in " + target);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
