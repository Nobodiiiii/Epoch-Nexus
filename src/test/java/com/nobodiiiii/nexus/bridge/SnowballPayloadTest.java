package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class SnowballPayloadTest {
    private static final String OWNER = "00000001-0000-0002-0000-000300000004";
    private static final String OTHER = "00000009-0000-0008-0000-000700000006";
    private static final String OLD_TILE = "xTile:-1s,yTile:-1s,zTile:-1s,inTile:-1b,inGround:0b,shake:0b,ownerName:''";
    private static final String V112_TILE = "xTile:-1,yTile:-1,zTile:-1,inTile:'minecraft:air',inGround:0b,shake:0b,ownerName:''";
    private static final String OLD_LIVE = "{OwnerKnown:1b,TicksInAir:7,TicksInGround:0}";
    private static final String V112_LIVE = "{OwnerKnown:1b,TicksInAir:4,TicksInGround:0,TicksExisted:3,IgnoreTime:-1}";
    private static final String DISPLAY = "{id:'minecraft:snowball',Count:1b,tag:{CustomModelData:17}}";

    public static void main(String[] args) throws Exception {
        for (String version : new String[]{"1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1"}) {
            WorldObjects.Actor current = actor("1.7.10",OLD_TILE,OLD_LIVE);
            ActorNbt projected = new ActorNbt(current,version);
            WorldObjects.Actor read = saved(current,version,projected);
            SnbtFields returning = SnbtFields.parse(new ActorNbt(read,"1.7.10").input());
            check(returning.raw("Motion").equals("[0.25d,-0.5d,1.25d]") && returning.integer("inTile",1) == -1,
                    "The current motion or archived inactive legacy tile did not return from " + version);
        }
        rejects(actor("1.7.10",OLD_TILE,null),"1.7.10");
        rejects(actor("1.12.2",V112_TILE,null),"1.20.1");
        rejects(actor("1.7.10",OLD_TILE.replace("''","'Player'"),OLD_LIVE),"1.20.1");
        verifyOwnerRules();
        verifyDisplayRules();
        verifyLegacyState();
    }

    private static void verifyOwnerRules() throws Exception {
        String ownerState = OLD_LIVE.replace("}",",Owner:'" + OWNER + "'}");
        WorldObjects.Actor named = actor("1.7.10",OLD_TILE.replace("''","'Player'"),ownerState);
        ActorNbt modern = new ActorNbt(named,"1.20.1");
        SnbtFields tag = SnbtFields.parse(modern.input());
        check(tag.raw("Owner").equals("[I;1,2,3,4]") && tag.raw("LeftOwner").equals("1b")
                && tag.raw("HasBeenShot").equals("1b"), "Settled old owner or already-launched state was lost");
        WorldObjects.Actor moved = saved(named,"1.20.1",modern);
        check(SnbtFields.parse(new ActorNbt(moved,"1.12.2").input()).get("ownerName").equals("Player"),
                "Verified same-owner legacy spelling was not restored");
        moved.payload = moved.payload.replace("[I;1,2,3,4]","[I;9,8,7,6]");
        moved.throwableState = moved.throwableState.replace(OWNER,OTHER);
        check(SnbtFields.parse(new ActorNbt(moved,"1.12.2").input()).get("ownerName").isEmpty(),
                "An older name was restored for a different owner UUID");
        rejects(actor("1.7.10",OLD_TILE,ownerState.replace("TicksInAir:7","TicksInAir:4")),"1.16.5");
        rejects(actor("1.20.1","Owner:[I;1,2,3,4],HasBeenShot:1b",null),"1.12.2");
        rejects(actor("1.20.1","HasBeenShot:0b",null),"1.16.5");
        rejects(actor("1.20.1","HasBeenShot:1b,NoGravity:1b",null),"1.7.10");
        check(SnbtFields.parse(new ActorNbt(actor("1.20.1","HasBeenShot:1b,NoGravity:1b",null),"1.12.2").input())
                .integer("NoGravity",0) == 1, "A native gravity override was lost");
    }

    private static void verifyDisplayRules() throws Exception {
        WorldObjects.Actor source = actor("1.20.1","HasBeenShot:1b,Item:" + DISPLAY,null);
        ActorNbt old = new ActorNbt(source,"1.7.10");
        check(old.item == null && !SnbtFields.parse(old.input()).has("Item"), "Legacy simulator received a modern display stack");
        WorldObjects.Actor carried = saved(source,"1.7.10",old);
        ActorNbt returned = new ActorNbt(carried,"1.18.2");
        check(SnbtFields.parse(returned.item).compound("tag").integer("CustomModelData",0) == 17
                && !SnbtFields.parse(returned.remainder()).has("@snowball_display"),
                "Current display metadata was lost or left duplicated in the archive");
        WorldObjects.Actor edited = saved(carried,"1.18.2",returned);
        SnbtFields changed = SnbtFields.parse(edited.payload);
        changed.raw("Item","{id:'minecraft:egg',Count:1b}");
        edited.payload = changed.toString();
        ActorNbt editedOld = new ActorNbt(edited,"1.12.2");
        check(SnbtFields.parse(new ActorNbt(saved(edited,"1.12.2",editedOld),"1.20.1").item).get("id").equals("minecraft:egg"),
                "An older portable item overwrote a new native display stack");
        SnbtFields cleared = SnbtFields.parse(edited.payload);
        cleared.remove("Item");
        edited.payload = cleared.toString();
        edited.item = DISPLAY;
        ActorNbt oldAgain = new ActorNbt(edited,"1.12.2");
        check(new ActorNbt(saved(edited,"1.12.2",oldAgain),"1.20.1").item == null,
                "Cleared native display was restored from a stale portable value");
    }

    private static void verifyLegacyState() throws Exception {
        String grounded = "xTile:2s,yTile:66s,zTile:3s,inTile:1b,inGround:1b,shake:0b,ownerName:''";
        String witness = OLD_LIVE.replace("TicksInGround:0}","TicksInGround:1199,Tile:{X:65538,Y:66,Z:3,Block:1}}");
        WorldObjects.Actor embedded = actor("1.7.10",grounded,witness);
        check(SnbtFields.parse(new ActorNbt(embedded,"1.7.10").throwableState).compound("Tile").integer("X",0) == 65538,
                "Verified original block contact was truncated");
        rejects(embedded,"1.12.2");
        rejects(actor("1.7.10",grounded,witness.replace("65538","65539")),"1.7.10");
        WorldObjects.Actor ignoring = actor("1.12.2",V112_TILE,V112_LIVE.replace("}",",Ignored:'" + OTHER + "'}"));
        check(SnbtFields.parse(new ActorNbt(ignoring,"1.12.2").throwableState).get("Ignored").equals(OTHER),
                "Legacy ignored actor was not preserved within the supported native simulation");
        rejects(ignoring,"1.18.2");
        WorldObjects.Actor shaken = actor("1.12.2",V112_TILE.replace("shake:0b","shake:-1b"),V112_LIVE);
        check(SnbtFields.parse(new ActorNbt(shaken,"1.7.10").input()).raw("shake").equals("-1b"),
                "Legacy unsigned shake lost its native byte representation");
        rejects(shaken,"1.16.5");
    }

    private static WorldObjects.Actor actor(String version,String fields,String state) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = "1.7.10".equals(version) ? "Snowball" : SnowballPayload.ID;
        actor.version = version;
        actor.uuid = "2bbff46b-6329-46b2-843a-bc0bbae25fee";
        actor.payload = "{id:'" + actor.type + "',Motion:[0.25d,-0.5d,1.25d]," + fields + "}";
        actor.throwableState = state;
        return actor;
    }

    private static WorldObjects.Actor saved(WorldObjects.Actor original,String target,ActorNbt projected) throws Exception {
        WorldObjects.Actor actor = actor(target,"",projected.throwableState);
        actor.uuid = original.uuid;
        SnbtFields tag = SnbtFields.parse(projected.input());
        String remaining = projected.remainder();
        if (remaining != null) {
            SnbtFields forge = tag.compound("ForgeData");
            forge.put(ActorNbt.CARRY,remaining);
            tag.raw("ForgeData",forge.toString());
        }
        actor.payload = tag.toString();
        actor.item = projected.item;
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor,String target) throws Exception {
        try { new ActorNbt(actor,target); }
        catch (IOException expected) { return; }
        throw new AssertionError("Unproved snowball activated in " + target);
    }

    private static void check(boolean value,String description) {
        if (!value) throw new AssertionError(description);
    }
}
