package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class EnderPearlPayloadTest {
    private static final String ID="b5d4b06a-dc51-4683-b7e5-2740a47cee51";
    private static final String OWNER="00000001-0000-0002-0000-000300000004";
    private static final String DIFFERENT="82dfbf08-7ecf-44a2-9bc2-44e5aff69591";
    private static final String[] VERSIONS={"1.7.10","1.12.2","1.16.5","1.18.2","1.20.1"};
    private static final String OLD="xTile:-1s,yTile:-1s,zTile:-1s,inTile:0b,inGround:0b,shake:0b,ownerName:''";
    private static final String V112="xTile:-1,yTile:-1,zTile:-1,inTile:'minecraft:air',inGround:0b,shake:0b,ownerName:''";
    private static final String FLIGHT="OwnerKnown:1b,TicksInAir:9,TicksInGround:0";
    private static final String V112_FLIGHT=FLIGHT+",TicksExisted:9,IgnoreTime:0,PearlThrowerKnown:1b";

    public static void main(String[] args) throws Exception {
        roundTripsUseTheOriginalVersionAndCurrentFlight();
        rejectsUnprovedOwnersAndPendingActions();
        copiesDoNotAcquireTheSourceOfAnotherPearl();
        nestedNativeTreesStayTogether();
        transfersOnlyVerifiedActorOwnersAndKeepsTheirLatestArrival();
        playerOwnerProofSurvivesAllSupportedPairs();
    }

    private static void roundTripsUseTheOriginalVersionAndCurrentFlight() throws Exception {
        for (String source:VERSIONS) for (String dest:VERSIONS) {
            WorldObjects.Actor original=ownerless(source);
            ActorNbt projected=new ActorNbt(original,dest);
            WorldObjects.Actor staged=saved(original,dest,projected);
            String provenance=EnderPearlPayload.transferSource(staged.payload,ID);
            check(source.equals(dest) ? provenance==null : source.equals(provenance),"Projection lost its original flight version");
            if ("1.12.2".equals(dest))
                check(SnbtFields.parse(staged.throwableState).integer("PearlThrowerKnown",0)==1,"1.12.2 acquired an unknown constructor thrower");
            SnbtFields edited=SnbtFields.parse(staged.payload);
            edited.raw("Motion","[0.75d,0.25d,-0.75d]");
            edited.raw("Pos","[16.25d,69.0d,1.0d]");
            staged.payload=edited.toString();
            ActorNbt returned=new ActorNbt(staged,source);
            check(EnderPearlPayload.transferSource(returned.input(),ID)==null,"Source version still held its native impact path");
            SnbtFields after=SnbtFields.parse(returned.input());
            check("[0.75d,0.25d,-0.75d]".equals(after.raw("Motion")) && "[16.25d,69.0d,1.0d]".equals(after.raw("Pos")),
                    "Restored older flight instead of the current native position and motion");
        }
        WorldObjects.Actor young=actor("1.12.2",V112,V112_FLIGHT.replace("TicksExisted:9","TicksExisted:0"));
        WorldObjects.Actor away=saved(young,"1.20.1",new ActorNbt(young,"1.20.1"));
        check(SnbtFields.parse(new ActorNbt(away,"1.12.2").throwableState).integer("TicksExisted",-1)==0,
                "A verified 1.12.2 initial ignore cursor was overwritten on return");
        check(SnbtFields.parse(new ActorNbt(ownerless("1.20.1"),"1.12.2").throwableState).integer("TicksExisted",-1)>=2,
                "A newer ownerless pearl acquired 1.12.2's newly created projectile ignore behavior");
        WorldObjects.Actor styled=ownerless("1.20.1");
        SnbtFields nativeStyle=SnbtFields.parse(styled.payload);
        nativeStyle.raw("Item","{id:'minecraft:ender_pearl',Count:1b,tag:{CustomModelData:42}}");
        styled.payload=nativeStyle.toString();
        WorldObjects.Actor old=saved(styled,"1.7.10",new ActorNbt(styled,"1.7.10"));
        SnbtFields atHit=SnbtFields.parse(old.payload);
        SnbtFields forge=atHit.compound("ForgeData"), origin=forge.compound(EnderPearlPayload.TRANSFER);
        origin.raw(EnderPearlPayload.HELD,"1b");
        forge.raw(EnderPearlPayload.TRANSFER,origin.toString());
        atHit.raw("ForgeData",forge.toString());
        old.payload=atHit.toString();
        WorldObjects.Actor redirected=saved(old,"1.16.5",new ActorNbt(old,"1.16.5"));
        check("1.20.1".equals(EnderPearlPayload.transferSource(redirected.payload,ID)),"A second target replaced the original version");
        check(SnbtFields.parse(redirected.payload).compound("ForgeData").compound(EnderPearlPayload.TRANSFER)
                .integer(EnderPearlPayload.HELD,0)==1,"A second target lost the held impact boundary");
        check(SnbtFields.parse(new ActorNbt(redirected,"1.20.1").item).compound("tag").integer("CustomModelData",0)==42,
                "A tagged renderer failed to survive both targets");
        SnbtFields cleared=SnbtFields.parse(redirected.payload);
        cleared.remove("Item");
        redirected.payload=cleared.toString();
        check(new ActorNbt(redirected,"1.20.1").item==null,"The source resurrected a cleared item");
    }

    private static void rejectsUnprovedOwnersAndPendingActions() throws Exception {
        WorldObjects.Actor legacy=actor("1.12.2",V112,V112_FLIGHT+",PearlThrower:'"+OWNER+"'");
        check(OWNER.equals(SnbtFields.parse(new ActorNbt(legacy,"1.12.2").throwableState).get("PearlThrower")),
                "The actual constructor thrower must stay distinct from the current owner");
        rejects(legacy,"1.20.1");
        rejects(actor("1.12.2",V112,FLIGHT+",TicksExisted:9,IgnoreTime:0"),"1.12.2");
        rejects(actor("1.7.10",OLD,null),"1.20.1");
        rejects(actor("1.7.10",OLD.replace("''","'name'"),FLIGHT),"1.20.1");
        WorldObjects.Actor owned=actor("1.20.1","LeftOwner:1b,HasBeenShot:1b,Owner:[I;1,2,3,4]",null);
        check(OWNER.equals(SnbtFields.parse(new ActorNbt(owned,"1.20.1").throwableState).get("Owner")),"Native owner UUID was lost");
        rejects(owned,"1.18.2");
        WorldObjects.Actor unshot=actor("1.20.1","HasBeenShot:0b",null);
        new ActorNbt(unshot,"1.20.1");
        rejects(unshot,"1.18.2");
        WorldObjects.Actor portal=actor("1.7.10",OLD,FLIGHT+",PearlPortal:1b,PearlPortalCounter:7,PearlPortalDirection:2");
        rejects(portal,"1.12.2");
        SnbtFields active=SnbtFields.parse(new ActorNbt(portal,"1.7.10").throwableState);
        check(active.integer("PearlPortalCounter",0)==7 && active.integer("PearlPortalDirection",0)==2,
                "The original native portal cursor was replaced by a synthesized state");
    }

    private static void copiesDoNotAcquireTheSourceOfAnotherPearl() throws Exception {
        WorldObjects.Actor original=ownerless("1.7.10");
        WorldObjects.Actor staged=saved(original,"1.20.1",new ActorNbt(original,"1.20.1"));
        staged.uuid=DIFFERENT;
        check(EnderPearlPayload.transferSource(staged.payload,DIFFERENT)==null,"Copied ForgeData authenticated a different pearl");
        check(EnderPearlPayload.transferSource(new ActorNbt(staged,"1.20.1").input(),ID)==null,"Retained another pearl's origin");
    }

    private static void nestedNativeTreesStayTogether() throws Exception {
        WorldObjects.Actor modern=actor("1.20.1","Passengers:[{id:'minecraft:pig',Passengers:[{id:'minecraft:ender_pearl'}]}]",null);
        modern.type="minecraft:boat";
        rejects(modern,"1.18.2");
        new ActorNbt(modern,"1.20.1");
        WorldObjects.Actor old=actor("1.7.10","Riding:{id:'ThrownEnderpearl'}",null);
        old.type="Pig";
        rejects(old,"1.12.2");
        WorldObjects.Actor unrelated=actor("1.20.1","Passengers:[{id:'minecraft:pig'}]",null);
        unrelated.type="minecraft:boat";
        new ActorNbt(unrelated,"1.18.2");
    }

    private static void transfersOnlyVerifiedActorOwnersAndKeepsTheirLatestArrival() throws Exception {
        String currentOwner=",Owner:'"+OWNER+"',OwnerKind:'actor'";
        WorldObjects.Actor pearl=actor("1.12.2",V112,V112_FLIGHT+currentOwner+",PearlThrower:'"+OWNER+"'");
        ActorNbt modern=new ActorNbt(pearl,"1.20.1");
        SnbtFields goal=SnbtFields.parse(modern.input());
        check(OWNER.equals(goal.compound("ForgeData").compound(EnderPearlPayload.TRANSFER).get("Owner")),
                "The staged native actor owner was not bound to its UUID");
        check("[I;1,2,3,4]".equals(goal.raw("Owner")),"The original UUID was not installed on the native pearl");
        WorldObjects.Actor away=saved(pearl,"1.20.1",modern);
        ActorNbt returned=new ActorNbt(away,"1.12.2");
        check(OWNER.equals(SnbtFields.parse(returned.throwableState).get("PearlThrower")),"Lost the real 1.12.2 collision exemption on return");
        rejects(pearl,"1.7.10");
        rejects(actor("1.12.2",V112,V112_FLIGHT+currentOwner+",PearlThrower:'"+DIFFERENT+"'"),"1.20.1");
        WorldObjects.Actor unbound=actor("1.20.1","HasBeenShot:1b", "OwnerKnown:1b,OwnerKind:'actor'");
        rejects(unbound,"1.16.5");

        WorldObjects.Actor creature=actor("1.20.1","Age:45,ForgeData:{NexusPearlArrival:{UUID:'"+ID+"',Pearl:'"+DIFFERENT+"'}}",null);
        creature.type="minecraft:cow";
        EnderPearlPayload.captureArrival(creature);
        check(DIFFERENT.equals(creature.pearlArrival),"The actual relocated actor did not carry the arrival witness");
        new ActorNbt(creature,"1.12.2");
        creature.uuid=OWNER;
        rejects(creature,"1.20.1");
    }

    private static void playerOwnerProofSurvivesAllSupportedPairs() throws Exception {
        for (String source:VERSIONS) for (String target:VERSIONS) {
            WorldObjects.Actor pearl=playerPearl(source);
            EnderPearlPayload.captureOwner(pearl);
            check(OWNER.equals(pearl.pearlOwner),"Native player owner did not reach the portable actor record");
            ActorNbt projected=new ActorNbt(pearl,target);
            SnbtFields provenance=SnbtFields.parse(projected.input()).compound("ForgeData").compound(EnderPearlPayload.TRANSFER);
            check(source.equals(target) ? provenance.empty() : OWNER.equals(provenance.get("Owner"))
                    && provenance.integer(EnderPearlPayload.PLAYER,0)==1,"Wrong staged player identity for "+source+" → "+target);
            WorldObjects.Actor away=saved(pearl,target,projected);
            ActorNbt home=new ActorNbt(away,source);
            check("player".equals(SnbtFields.parse(home.throwableState).get(EnderPearlPayload.OWNER_KIND))
                    && EnderPearlPayload.transferSource(home.input(),ID)==null,"Player ownership or return boundary was lost");
            if (!source.equals(target)) {
                SnbtFields altered=SnbtFields.parse(away.throwableState);
                altered.put(EnderPearlPayload.OWNER_KIND,"actor");
                away.throwableState=altered.toString();
                rejects(away,source);
            }
        }
        WorldObjects.Actor recaptured=playerPearl("1.20.1");
        EnderPearlPayload.captureOwner(recaptured);
        recaptured.throwableState="{OwnerKnown:1b}";
        EnderPearlPayload.captureOwner(recaptured);
        check(recaptured.pearlOwner==null,"A fresh ownerless capture retained a prior pearl owner");
    }

    private static WorldObjects.Actor playerPearl(String version) {
        String owner=",Owner:'"+OWNER+"',OwnerKind:'player'";
        if ("1.7.10".equals(version)) return actor(version,OLD,FLIGHT+owner);
        if ("1.12.2".equals(version)) return actor(version,V112,V112_FLIGHT+owner+",PearlThrower:'"+OWNER+"'");
        String nativeFields="LeftOwner:1b,Owner:[I;1,2,3,4]";
        String state="OwnerKnown:1b,LeftOwner:1b"+owner;
        if (!"1.16.5".equals(version)) { nativeFields+=",HasBeenShot:1b"; state+=",HasBeenShot:1b"; }
        return actor(version,nativeFields,state);
    }

    private static WorldObjects.Actor ownerless(String version) {
        if ("1.7.10".equals(version)) return actor(version,OLD,FLIGHT);
        if ("1.12.2".equals(version)) return actor(version,V112,V112_FLIGHT);
        return actor(version,"1.16.5".equals(version) ? "LeftOwner:1b" : "LeftOwner:1b,HasBeenShot:1b",null);
    }

    private static WorldObjects.Actor actor(String version,String fields,String state) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.type="1.7.10".equals(version) ? "ThrownEnderpearl" : EnderPearlPayload.ID;
        actor.version=version;
        actor.uuid=ID;
        actor.payload="{Motion:[0.25d,0.0d,-0.75d],Pos:[3.0d,65.0d,1.0d],"+fields+"}";
        actor.throwableState=state==null ? null : "{"+state+"}";
        return actor;
    }

    private static WorldObjects.Actor saved(WorldObjects.Actor original,String version,ActorNbt view) throws Exception {
        WorldObjects.Actor actor=actor(version,"",null);
        SnbtFields tag=SnbtFields.parse(view.input());
        String extras=view.remainder();
        if (extras!=null) {
            SnbtFields forge=tag.compound("ForgeData");
            forge.put(ActorNbt.CARRY,extras);
            tag.raw("ForgeData",forge.toString());
        }
        actor.payload=tag.toString();
        actor.throwableState=view.throwableState;
        actor.item=view.item;
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor,String version) throws Exception {
        try { new ActorNbt(actor,version); }
        catch (IOException expected) { return; }
        throw new AssertionError("Activated an unverified ender pearl in "+version);
    }

    private static void check(boolean expected,String detail) {
        if (!expected) throw new AssertionError(detail);
    }
}
