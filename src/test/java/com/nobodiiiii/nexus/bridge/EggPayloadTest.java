package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class EggPayloadTest {
    private static final String EGG="2bbff46b-6329-46b2-843a-bc0bbae25fee";
    private static final String CHICK="aae993b2-3188-45a8-946e-fd60efcefc38";
    private static final String[] VERSIONS={"1.7.10","1.12.2","1.16.5","1.18.2","1.20.1"};

    public static void main(String[] args) throws Exception {
        eggFlightAndDisplayRoundTrips();
        chickenEditsSupersedeTheOlderSnapshot();
        chickenProvenanceBelongsToTheCurrentNativeUuid();
    }

    private static void eggFlightAndDisplayRoundTrips() throws Exception {
        WorldObjects.Actor old=actor(EggPayload.ID,"1.7.10",EGG,
                "{id:'epoch_nexus:legacy_egg',xTile:-1s,yTile:-1s,zTile:-1s,inTile:-1b,inGround:0b,shake:0b,ownerName:'',Motion:[0.25d,0.5d,1.25d]}");
        old.throwableState="{OwnerKnown:1b,TicksInAir:7,TicksInGround:0}";
        for (String version:VERSIONS) {
            ActorNbt projected=new ActorNbt(old,version);
            check(projected.item==null,"A default egg acquired a custom display in "+version);
            SnbtFields returned=SnbtFields.parse(new ActorNbt(saved(old,version,projected),"1.7.10").input());
            check("[0.25d,0.5d,1.25d]".equals(returned.raw("Motion")) && returned.integer("inTile",0)==-1,
                    "Changed original egg flight through "+version);
        }
        WorldObjects.Actor styled=actor(EggPayload.ID,"1.20.1",EGG,
                "{id:'minecraft:egg',Motion:[0.25d,0.5d,1.25d],HasBeenShot:1b,Item:{id:'minecraft:egg',Count:1b,tag:{CustomModelData:19}}}");
        WorldObjects.Actor hidden=saved(styled,"1.7.10",new ActorNbt(styled,"1.7.10"));
        ActorNbt restored=new ActorNbt(hidden,"1.18.2");
        check(SnbtFields.parse(restored.item).compound("tag").integer("CustomModelData",0)==19,
                "The original egg display was lost in the older version");
        WorldObjects.Actor cleared=saved(hidden,"1.18.2",restored);
        SnbtFields now=SnbtFields.parse(cleared.payload);
        now.remove("Item");
        cleared.payload=now.toString();
        cleared.item=restored.item;
        check(new ActorNbt(saved(cleared,"1.7.10",new ActorNbt(cleared,"1.7.10")),"1.20.1").item==null,
                "Restored a custom display that the current native save omitted");
    }

    private static void chickenEditsSupersedeTheOlderSnapshot() throws Exception {
        WorldObjects.Actor nativeChick=actor(EggPayload.CHICKEN,"1.20.1",CHICK,
                "{Age:-24000,ForcedAge:150,IsChickenJockey:0b,EggLayTime:6753}");
        for (String version:VERSIONS) {
            ActorNbt projected=new ActorNbt(nativeChick,version);
            ActorNbt returned=new ActorNbt(saved(nativeChick,version,projected),"1.20.1");
            SnbtFields current=SnbtFields.parse(returned.input());
            check(current.integer("Age",0)==-24000 && current.integer("ForcedAge",0)==150
                    && current.integer("EggLayTime",0)==6753,"Lost native chicken timing through "+version);
        }
        ActorNbt old=new ActorNbt(nativeChick,"1.7.10");
        SnbtFields input=SnbtFields.parse(old.input());
        check(!input.has("EggLayTime") && !input.has("ForcedAge")
                && SnbtFields.parse(old.chickenState).integer("EggLayTime",0)==6753,
                "1.7.10 received a field that does not belong to its native chicken tag");
        WorldObjects.Actor older=saved(nativeChick,"1.7.10",old);
        SnbtFields edited=SnbtFields.parse(older.payload);
        edited.number("Age",0);
        edited.raw("IsChickenJockey","1b");
        older.payload=edited.toString();
        older.chickenState="{EggLayTime:185}";
        ActorNbt modern=new ActorNbt(older,"1.16.5");
        SnbtFields current=SnbtFields.parse(modern.input());
        check(current.integer("Age",-1)==0 && current.integer("ForcedAge",0)==150
                && current.integer("EggLayTime",0)==185 && current.integer("IsChickenJockey",0)==1,
                "The old chicken's real changes were overwritten by portable state");
        WorldObjects.Actor reset=saved(older,"1.16.5",modern);
        current.number("ForcedAge",0);
        reset.payload=current.toString();
        ActorNbt backOld=new ActorNbt(reset,"1.7.10");
        check(SnbtFields.parse(new ActorNbt(saved(reset,"1.7.10",backOld),"1.20.1").input()).integer("ForcedAge",-1)==0,
                "A current ForcedAge reset resurrected an older value");

        WorldObjects.Actor historical=actor("Chicken","1.7.10",CHICK,"{Age:0,IsChickenJockey:0b}");
        check(new ActorNbt(historical,"1.7.10").chickenState==null,"Historical missing timer was invented");
        rejects(historical,"1.20.1");
        historical.chickenState="{EggLayTime:17s}";
        rejects(historical,"1.20.1");
    }

    private static void chickenProvenanceBelongsToTheCurrentNativeUuid() throws Exception {
        String forge="{Age:0,EggLayTime:15,ForgeData:{NexusEggHatchOrigin:'"+EGG+"',NexusEggHatchChick:'"+CHICK+"'}}";
        WorldObjects.Actor original=actor(EggPayload.CHICKEN,"1.20.1",CHICK,forge);
        EggPayload.captureOrigin(original);
        check(EGG.equals(original.eggOrigin),"Native hatch origin was not captured");
        WorldObjects.Actor transported=saved(original,"1.7.10",new ActorNbt(original,"1.7.10"));
        check(EGG.equals(transported.eggOrigin),"Legacy transport failed to preserve the exact hatch provenance");
        WorldObjects.Actor copy=actor(EggPayload.CHICKEN,"1.20.1",EGG,forge);
        EggPayload.captureOrigin(copy);
        check(copy.eggOrigin==null,"A copied marker certified a different native chicken");
        copy.eggOrigin=EGG;
        rejects(copy,"1.7.10");
    }

    private static WorldObjects.Actor actor(String type,String version,String uuid,String payload) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.type=type;
        actor.version=version;
        actor.uuid=uuid;
        actor.payload=payload;
        return actor;
    }

    private static WorldObjects.Actor saved(WorldObjects.Actor original,String version,ActorNbt projected) throws IOException {
        SnbtFields tag=SnbtFields.parse(projected.input());
        if (projected.remainder()!=null) {
            SnbtFields forge=tag.compound("ForgeData");
            forge.put(ActorNbt.CARRY,projected.remainder());
            tag.raw("ForgeData",forge.toString());
        }
        WorldObjects.Actor saved=actor(original.type,version,original.uuid,tag.toString());
        saved.throwableState=projected.throwableState;
        saved.chickenState=projected.chickenState;
        EggPayload.captureOrigin(saved);
        return saved;
    }

    private static void rejects(WorldObjects.Actor actor,String target) throws Exception {
        try { new ActorNbt(actor,target); }
        catch (IOException expected) { return; }
        throw new AssertionError("Accepted unverifiable chicken state in "+target);
    }

    private static void check(boolean value,String description) {
        if (!value) throw new AssertionError(description);
    }
}
