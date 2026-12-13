package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class DragonFireballStateTest {
    private static final String PHYSICS = "Motion:[0.25d,-0.5d,1.25d],power:[0.05d,0.0d,-0.02d]";
    private static final String OWNER = "00000001-0000-0002-0000-000300000004";
    private static final String LEGACY = "direction:[0.25d,-0.5d,1.25d],life:53";
    private static final String MODERN = "Owner:[I;1,2,3,4],LeftOwner:1b,HasBeenShot:1b";

    public static void main(String[] args) throws Exception {
        WorldObjects.Actor newest = ball("1.20.1", MODERN, null);
        for (String target : new String[]{"1.12.2", "1.16.5", "1.18.2", "1.20.1"}) {
            ActorNbt outbound = new ActorNbt(newest, target);
            SnbtFields nativeTag = SnbtFields.parse(outbound.input());
            SnbtFields portable = SnbtFields.parse(outbound.fireballState);
            check(portable.get("Owner").equals(OWNER), "Owner UUID changed on " + target);
            if (target.equals("1.12.2")) {
                check(nativeTag.raw("direction").equals(nativeTag.raw("Motion")) && !nativeTag.has("Owner")
                        && portable.integer("TicksInAir", -1) == 25, "Legacy motion or shooter grace differs");
                nativeTag.raw("Motion", "[0.75d,-0.5d,1.25d]");
                nativeTag.raw("direction", nativeTag.raw("Motion"));
            }
            WorldObjects.Actor saved = ball(target, "", outbound.fireballState);
            saved.payload = nativeTag.toString();
            SnbtFields returned = SnbtFields.parse(new ActorNbt(saved, "1.20.1").input());
            check(returned.raw("Owner").equals("[I;1,2,3,4]") && returned.integer("HasBeenShot", 0) == 1,
                    "Owner or launch state changed after " + target);
            if (target.equals("1.12.2")) check(returned.raw("Motion").equals("[0.75d,-0.5d,1.25d]"),
                    "A current legacy edit was overwritten with earlier motion");
        }

        WorldObjects.Actor old = ball("1.12.2", LEGACY, "{OwnerKnown:1b,Owner:'" + OWNER + "',TicksInAir:137,Life:53}");
        ActorNbt forward = new ActorNbt(old, "1.18.2");
        WorldObjects.Actor saved = ball("1.18.2", "", forward.fireballState);
        saved.payload = forward.input();
        ActorNbt returned = new ActorNbt(saved, "1.12.2");
        check(SnbtFields.parse(returned.fireballState).integer("TicksInAir", -1) == 137
                && SnbtFields.parse(returned.input()).integer("life", -1) == 53, "Legacy lifetime was lost in modern storage");

        rejects(newest, "1.7.10");
        rejects(ball("1.12.2", LEGACY, null), "1.12.2");
        rejects(ball("1.12.2", LEGACY, "{OwnerKnown:1b,Owner:'" + OWNER + "',TicksInAir:24}"), "1.20.1");
        rejects(ball("1.20.1", "Owner:[I;1,2,3,4],HasBeenShot:1b", null), "1.12.2");
        rejects(ball("1.20.1", "Owner:[I;1,2,3,4],LeftOwner:1b,HasBeenShot:0b", null), "1.16.5");
        rejects(ball("1.20.1", "Owner:[I;1,2,3],LeftOwner:1b,HasBeenShot:1b", null), "1.20.1");
        rejects(ball("1.20.1", "HasBeenShot:1s", null), "1.20.1");
        rejects(ball("1.12.2", "direction:[0.0d,0.0d,0.0d],life:53", old.fireballState), "1.20.1");
        WorldObjects.Actor badPower = ball("1.20.1", MODERN, null);
        badPower.payload = badPower.payload.replace("0.05d", "0.05f");
        rejects(badPower, "1.18.2");

        WorldObjects.Actor cloud = ball("1.20.1", "", null);
        cloud.type = "minecraft:area_effect_cloud";
        cloud.payload = "{ForgeData:{" + DragonFireballState.CLOUD_ORIGIN + ":'" + OWNER + "',"
                + DragonFireballState.CLOUD_IDENTITY + ":'" + cloud.uuid + "'}}";
        DragonFireballState.captureCloud(cloud);
        check(OWNER.equals(cloud.fireballOrigin), "Exact native cloud cannot prove its origin");
        cloud.uuid = OWNER;
        cloud.fireballOrigin = null;
        DragonFireballState.captureCloud(cloud);
        check(cloud.fireballOrigin == null, "A different cloud inherited copied impact identity");
    }

    private static WorldObjects.Actor ball(String version, String fields, String state) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = DragonFireballState.ID;
        actor.uuid = "2bbff46b-6329-46b2-843a-bc0bbae25fee";
        actor.version = version;
        actor.payload = "{id:'minecraft:dragon_fireball'," + PHYSICS + (fields.isEmpty() ? "" : "," + fields) + "}";
        actor.fireballState = state;
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor, String target) throws Exception {
        try {
            new ActorNbt(actor, target);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Unverified dragon fireball activated in " + target);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
