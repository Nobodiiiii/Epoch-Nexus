package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;

public final class ActorRidingTreesTest {
    private static final String OLD="1.7.10", NEW="1.20.1";
    private static final UUID TOP=new UUID(0,1), MIDDLE=new UUID(0,2), BOTTOM=new UUID(0,3);

    public static void main(String[] args) throws Exception {
        String old=tag(OLD,TOP,"Pig",",Riding:"+tag(OLD,MIDDLE,"MinecartRideable",",Riding:"+tag(OLD,BOTTOM,"Boat","")));
        String modern=tag(NEW,BOTTOM,"minecraft:boat",",Passengers:["+tag(NEW,MIDDLE,"minecraft:minecart",
                ",Passengers:["+tag(NEW,TOP,"minecraft:pig","")+"]")+"]");
        Adapter target=new Adapter(NEW);
        WorldObjects.Actor actor=actor(OLD,TOP,"minecraft:pig",old);
        Native projected=target.project(actor);
        check(projected.uuid.equals(BOTTOM) && projected.passengers.get(0).uuid.equals(MIDDLE)
                && projected.passengers.get(0).passengers.get(0).uuid.equals(TOP),"Legacy native root was not inverted");
        check(actor.payload.equals(old) && actor.uuid.equals(TOP.toString()),"Projection changed the source record");

        target=new Adapter(OLD);
        projected=target.project(actor(NEW,BOTTOM,"minecraft:boat",modern));
        check(projected.uuid.equals(TOP) && projected.vehicle.uuid.equals(MIDDLE)
                && projected.vehicle.vehicle.uuid.equals(BOTTOM),"Modern native root was not inverted");

        String branch=tag(NEW,BOTTOM,"minecraft:boat",",Passengers:["+tag(NEW,MIDDLE,"minecraft:minecart","")
                +","+tag(NEW,TOP,"minecraft:pig","")+"]");
        target=new Adapter("1.18.2");
        projected=target.project(actor(NEW,BOTTOM,"minecraft:boat",branch));
        check(projected.passengers.get(0).uuid.equals(MIDDLE) && projected.passengers.get(1).uuid.equals(TOP),
                "A compatible branch changed passenger ordering");
        Adapter oldest=new Adapter(OLD);
        reject(()->oldest.project(actor(NEW,BOTTOM,"minecraft:boat",branch)));
        check(oldest.decoded.isEmpty() && oldest.linked==0,"Legacy activated part of a multiple passenger tree");

        Adapter unsupported=new Adapter(NEW);
        unsupported.unsupported=BOTTOM;
        check(unsupported.project(actor)==null && unsupported.decoded.containsKey(MIDDLE) && unsupported.linked==0,
                "An unsupported node still allowed another member to mount");
        Adapter omitted=new Adapter(NEW);
        omitted.omit=TOP;
        check(omitted.project(actor)==null,"A native serializer dropped a passenger without rejecting its tree");

        String dup=tag(NEW,BOTTOM,"minecraft:boat",",Passengers:["+tag(NEW,BOTTOM,"minecraft:pig","")+"]");
        reject(()->oldest.project(actor(NEW,BOTTOM,"minecraft:boat",dup)));
        reject(()->oldest.project(actor(NEW,TOP,"minecraft:boat",modern)));
        String crossColumn=old.replace("id:'Boat',Pos:[0d", "id:'Boat',Pos:[16d");
        Adapter sameColumn=new Adapter(NEW);
        check(sameColumn.project(actor(OLD,TOP,"minecraft:pig",crossColumn))==null && sameColumn.decoded.isEmpty(),
                "A root inversion across chunk columns still projected");

        ActorRidingTrees.capture(actor,member->{
            if (member.uuid.equals(MIDDLE.toString())) member.portableItems="native middle stack witness";
            if (member.uuid.equals(BOTTOM.toString())) member.portableVehicleDisplay="native display witness";
        });
        Adapter witnessed=new Adapter(NEW);
        check(witnessed.project(actor)!=null && witnessed.decoded.get(MIDDLE).portableItems.equals("native middle stack witness")
                && witnessed.decoded.get(BOTTOM).portableVehicleDisplay.equals("native display witness"),
                "Detached node lost native capture evidence");
        actor.payload=old.replace("id:'MinecartRideable',Pos:[0d", "id:'MinecartRideable',Pos:[1d");
        reject(()->witnessed.project(actor));
        actor.payload=old;
        ActorRidingTrees.capture(actor,member->{});
        check(actor.ridingNodes==null,"New source capture retained deleted portable fields");
    }

    private static final class Native {
        final UUID uuid;
        final String id;
        final List<Native> passengers=new ArrayList<>();
        Native vehicle;

        Native(WorldObjects.Actor actor) {
            uuid=UUID.fromString(actor.uuid);
            id=actor.type;
        }
    }

    private static final class Adapter {
        final String target;
        final Map<UUID,WorldObjects.Actor> decoded=new HashMap<>();
        UUID unsupported,omit;
        int linked;

        Adapter(String target) { this.target=target; }

        Native project(WorldObjects.Actor actor) throws Exception {
            return ActorRidingTrees.project(actor,target,record->{
                SnbtFields node=SnbtFields.parse(record.payload);
                check(!node.has("Riding") && !node.has("Passengers"),"Node reached NBT projection with attachments");
                Native fresh=new Native(record);
                decoded.put(fresh.uuid,record);
                return fresh.uuid.equals(unsupported)?null:fresh;
            },(rider,mount)->{
                linked++;
                mount.passengers.add(rider);
                rider.vehicle=mount;
                return true;
            },this::save);
        }

        String save(Native node) {
            String edges="";
            if (OLD.equals(target) && node.vehicle!=null) edges=",Riding:"+save(node.vehicle);
            if (!OLD.equals(target) && !node.passengers.isEmpty()) {
                StringJoiner children=new StringJoiner(",",",Passengers:[","]");
                for (Native passenger:node.passengers) if (!passenger.uuid.equals(omit)) children.add(save(passenger));
                edges=children.toString();
            }
            return tag(target,node.uuid,node.id,edges);
        }
    }

    private static WorldObjects.Actor actor(String version,UUID root,String type,String payload) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.version=version;
        actor.uuid=root.toString();
        actor.type=type;
        actor.payload=payload;
        return actor;
    }

    private static String tag(String version,UUID uuid,String id,String edges) {
        String identity=OLD.equals(version)?"UUIDMost:0L,UUIDLeast:"+uuid.getLeastSignificantBits()+"L"
                :"UUID:[I;0,0,0,"+uuid.getLeastSignificantBits()+"]";
        return "{"+identity+",id:'"+id+"',Pos:[0d,64d,0d]"+edges+"}";
    }

    @FunctionalInterface
    private interface Checked { void run() throws Exception; }

    private static void reject(Checked checked) throws Exception {
        try {
            checked.run();
            throw new AssertionError("Invalid tree was accepted");
        } catch (IOException expected) {
            // Invalid metadata must be rejected before the tree can enter a native world.
        }
    }

    private static void check(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
    }
}
