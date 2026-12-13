package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ExperienceOrbPayloadTest {
    private static final String ORB = "2bbff46b-6329-46b2-843a-bc0bbae25fee";
    private static final String BOTTLE = "a8fe8f75-3e1a-4f12-9628-92b3d502472e";

    public static void main(String[] args) throws Exception {
        WorldObjects.Actor legacy = orb("1.7.10","Health:-56s,Age:412s,Value:7s",
                "{Health:200,Age:412,Value:7,Count:1,PickupDelay:0}");
        for (String version : new String[]{"1.12.2", "1.16.5", "1.18.2", "1.20.1", "1.7.10"}) {
            ActorNbt view = new ActorNbt(legacy,version);
            SnbtFields raw = SnbtFields.parse(view.input());
            check(raw.raw("Health").equals(version.equals("1.7.10") ? "-56s" : "200s"), "Logical health changed in " + version);
            check(raw.has("Count") == (version.equals("1.18.2") || version.equals("1.20.1")), "Wrong count encoding in " + version);
            SnbtFields live = SnbtFields.parse(view.experienceState);
            check(live.integer("Health",0)==200 && live.integer("Age",0)==412 && live.integer("Value",0)==7,
                    "Experience orb state was lost in " + version);
            legacy = saved(legacy,version,view);
        }

        WorldObjects.Actor grouped = orb("1.20.1","Health:5s,Age:470s,Value:3s,Count:11",
                "{Health:5,Age:470,Value:3,Count:11}");
        check(SnbtFields.parse(new ActorNbt(grouped,"1.18.2").input()).integer("Count",0)==11,
                "Newer native group count changed");
        rejects(grouped,"1.16.5");
        rejects(grouped,"1.7.10");

        WorldObjects.Actor liveWidth = orb("1.18.2","Health:-31072s,Age:12s,Value:-25536s,Count:1",
                "{Health:100000,Age:12,Value:40000,Count:1}");
        ActorNbt relocated = new ActorNbt(liveWidth,"1.12.2");
        check(SnbtFields.parse(relocated.experienceState).integer("Value",0)==40000,
                "A witnessed native INT was overwritten by its lower wire bits");
        liveWidth.experienceState = liveWidth.experienceState.replace("40000","40001");
        rejects(liveWidth,"1.20.1");

        WorldObjects.Actor delayed = orb("1.12.2","Health:5s,Age:1s,Value:3s",
                "{Health:5,Age:1,Value:3,Count:1,PickupDelay:7}");
        check(SnbtFields.parse(new ActorNbt(delayed,"1.16.5").experienceState).integer("PickupDelay",0)==7,
                "A supported pickup delay was silently replaced by zero");
        rejects(delayed,"1.18.2");
        WorldObjects.Actor historical = orb("1.7.10","Health:-1s,Age:30s,Value:3s",null);
        SnbtFields known = SnbtFields.parse(new ActorNbt(historical,"1.7.10").experienceState);
        check(known.integer("Health",0)==255 && !known.has("PickupDelay"), "Historical native load invented a live delay or misread health");
        rejects(historical,"1.20.1");

        WorldObjects.Actor marked = orb("1.20.1","Health:5s,Age:0s,Value:1s,Count:1,ForgeData:{"
                + ExperienceOrbPayload.IMPACT_ORIGIN + ":'" + BOTTLE + "'," + ExperienceOrbPayload.IMPACT_ORB + ":'" + ORB + "'}",null);
        ExperienceOrbPayload.captureImpact(marked);
        check(BOTTLE.equals(marked.experienceImpact),"A native accepted orb lost its original bottle marker");
        WorldObjects.Actor old = saved(marked,"1.7.10",new ActorNbt(marked,"1.7.10"));
        ExperienceOrbPayload.captureImpact(old);
        check(BOTTLE.equals(old.experienceImpact),"Older projection dropped the original linked result");
        old.uuid=BOTTLE;
        old.experienceImpact=null;
        ExperienceOrbPayload.captureImpact(old);
        check(old.experienceImpact==null,"A different UUID inherited the bottle outcome marker");

        WorldObjects.Actor bottle=new WorldObjects.Actor();
        bottle.type="ThrownExpBottle";
        bottle.version="1.7.10";
        bottle.uuid=BOTTLE;
        bottle.payload="{id:'ThrownExpBottle',Motion:[0.0d,-0.2d,0.1d],xTile:-1s,yTile:-1s,zTile:-1s,inTile:-1b,inGround:0b,shake:0b,ownerName:''}";
        bottle.throwableState="{OwnerKnown:1b,TicksInAir:9,TicksInGround:0}";
        ActorNbt bottleView=new ActorNbt(bottle,"1.20.1");
        check(SnbtFields.parse(bottleView.input()).integer("HasBeenShot",0)==1 && bottleView.item==null
                && WorldObjects.localType(bottle,"1.12.2").equals("minecraft:xp_bottle"), "Native bottle launch or alias became a different throwable");
    }

    private static WorldObjects.Actor orb(String version,String fields,String state) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.uuid=ORB;
        actor.type=version.equals("1.7.10") ? "XPOrb" : ExperienceOrbPayload.ID;
        actor.version=version;
        actor.payload="{id:'"+actor.type+"',"+fields+"}";
        actor.experienceState=state;
        return actor;
    }

    private static WorldObjects.Actor saved(WorldObjects.Actor original,String target,ActorNbt view) throws Exception {
        WorldObjects.Actor actor=orb(target,"",view.experienceState);
        actor.payload=view.input();
        actor.uuid=original.uuid;
        actor.experienceImpact=original.experienceImpact;
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor,String target) throws Exception {
        try { new ActorNbt(actor,target); }
        catch (IOException expected) { return; }
        throw new AssertionError("Unverified experience orb activated in " + target);
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
    }
}
