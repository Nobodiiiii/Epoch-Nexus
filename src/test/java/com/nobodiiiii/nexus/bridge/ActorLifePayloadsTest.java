package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

public final class ActorLifePayloadsTest {
    private static final String OLD="1.7.10", NAMED="1.12.2", NETHER="1.16.5", NEW="1.20.1";
    private static final String UUID="00000001-0000-0002-0000-000300000004";

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }

    private static WorldObjects.Actor actor(String type,String version,String payload) {
        WorldObjects.Actor actor=new WorldObjects.Actor();
        actor.type=type;
        actor.version=version;
        actor.payload=payload;
        return actor;
    }

    private static SnbtFields project(String type,String source,String target,String raw) throws IOException {
        SnbtFields data=SnbtFields.parse(raw);
        ActorLifePayloads.project(ActorLifePayloads.canonicalType(type,source,data),source,target,data);
        return data;
    }

    private static void parked(String type,String source,String target,String raw) throws Exception {
        try {
            project(type,source,target,raw);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected whole-entity preservation for " + type + " " + raw);
    }

    private static void horses() throws Exception {
        String[] types={"horse","donkey","mule","zombie_horse","skeleton_horse"};
        for(int kind=0;kind<types.length;kind++) {
            String raw="{id:'EntityHorse',Type:"+kind+",Variant:"+(kind==0?258:0)+",ChestedHorse:0b,Tame:0b,OwnerUUID:''}";
            WorldObjects.Actor old=actor("minecraft:horse",OLD,raw);
            String canonical="minecraft:"+types[kind];
            equal(canonical,WorldObjects.canonicalType(old,SnbtFields.parse(raw)));
            equal(canonical,WorldObjects.localType(old,NEW));
            equal("EntityHorse",WorldObjects.localType(actor(canonical,NEW,"{}"),OLD));
            SnbtFields modern=project("minecraft:horse",OLD,NEW,raw);
            equal(false,modern.has("Type"));
            equal(kind==0,modern.has("Variant"));
            SnbtFields back=project(canonical,NEW,OLD,modern.toString());
            equal(kind,back.integer("Type",-1));
            equal("",back.get("OwnerUUID"));
            equal(false,project(canonical,NEW,NAMED,modern.toString()).has("OwnerUUID"));
        }
        SnbtFields chested=project("minecraft:horse",OLD,NEW,"{Type:1,ChestedHorse:1b,Age:-100,InLove:42,"
                +"Items:[{Slot:2b,id:'minecraft:stick',Count:1b}],SaddleItem:{id:'minecraft:saddle',Count:1b}}");
        equal("[{Slot:2b,id:'minecraft:stick',Count:1b}]",chested.raw("Items"));
        equal(-100,chested.integer("Age",0));
        equal(42,chested.integer("InLove",0));
        equal("minecraft:saddle",project("minecraft:horse",OLD,NAMED,"{Saddle:1b}").compound("SaddleItem").get("id"));
        parked("minecraft:horse",OLD,NEW,"{Type:5}");
        parked("minecraft:horse",OLD,NEW,"{Type:0,Variant:7}");
        parked("minecraft:mule",NEW,OLD,"{ChestedHorse:1b,Items:[{Slot:1b,id:'minecraft:stone',Count:1b}]}");
    }

    private static void splitMobs() throws Exception {
        WorldObjects.Actor wither=actor("minecraft:skeleton",OLD,"{id:'Skeleton',SkeletonType:1b}");
        equal("minecraft:wither_skeleton",WorldObjects.localType(wither,NEW));
        equal("Skeleton",WorldObjects.localType(actor("minecraft:wither_skeleton",NEW,"{}"),OLD));
        equal("1b",project("minecraft:wither_skeleton",NEW,OLD,"{}").raw("SkeletonType"));
        parked("minecraft:skeleton",OLD,NEW,"{SkeletonType:2b}");
        for(String name:Arrays.asList("guardian","elder_guardian","stray","husk","drowned"))
            parked("minecraft:"+name,NEW,OLD,"{}");
        parked("minecraft:drowned",NEW,NAMED,"{}");
        WorldObjects.Actor original=actor("minecraft:zombie",OLD,"{id:'Zombie',IsVillager:1b,ConversionTime:-1}");
        equal("minecraft:zombie_villager",WorldObjects.localType(original,NEW));
        equal("Zombie",WorldObjects.localType(actor("minecraft:zombie_villager",NETHER,"{}"),OLD));
        SnbtFields modern=project(original.type,OLD,NEW,original.payload);
        equal("minecraft:farmer",modern.compound("VillagerData").get("profession"));
        equal("1b",project("minecraft:zombie_villager",NEW,OLD,modern.toString()).raw("IsVillager"));
        parked("minecraft:zombie_villager",NEW,OLD,modern.toString().replace("minecraft:farmer","minecraft:librarian"));
    }

    private static void pets() throws Exception {
        String raw="{id:'Ozelot',CatType:1,OwnerUUID:'"+UUID+"',Sitting:1b}";
        WorldObjects.Actor old=actor("minecraft:ocelot",OLD,raw);
        equal("minecraft:cat",WorldObjects.localType(old,NEW));
        equal("minecraft:ocelot",WorldObjects.localType(old,NAMED));
        SnbtFields newest=project(old.type,OLD,NEW,raw);
        equal("minecraft:black",newest.get("variant"));
        equal("[I;1,2,3,4]",newest.raw("Owner"));
        equal(1,project("minecraft:cat",NEW,NETHER,newest.toString()).integer("CatType",-1));
        equal(UUID,project("minecraft:cat",NEW,NAMED,newest.toString()).get("OwnerUUID"));
        parked("minecraft:cat",NEW,OLD,newest.toString().replace("minecraft:black","minecraft:tabby"));
        parked("minecraft:cat",NEW,OLD,newest.toString().replace("Sitting", "CollarColor"));
        parked("minecraft:cat",NEW,OLD,"{variant:'minecraft:black',Sitting:0b}");
        parked("minecraft:ocelot",NEW,OLD,"{Trusting:1b}");
        parked("minecraft:wolf",OLD,NEW,"{Owner:'APlayer',Sitting:1b}");
        SnbtFields wolf=project("minecraft:wolf",NAMED,NEW,"{OwnerUUIDMost:4294967298L,OwnerUUIDLeast:12884901892L,"
                +"Sitting:1b,CollarColor:1b,Angry:0b,Age:-15,InLove:7,Leashed:1b,Leash:{X:3,Y:60,Z:-4}}");
        equal("[I;1,2,3,4]",wolf.raw("Owner"));
        equal("14b",wolf.raw("CollarColor"));
        equal("1b",wolf.raw("Sitting"));
        equal(false,wolf.has("Leashed"));
        SnbtFields back=project("minecraft:wolf",NEW,OLD,wolf.toString());
        equal("1b",back.raw("Leashed"));
        equal(-4,back.compound("Leash").integer("Z",0));
        equal("14b",back.raw("CollarColor"));
        equal("1b",project("minecraft:wolf",OLD,NAMED,back.toString()).raw("CollarColor"));
        equal(UUID,back.get("OwnerUUID"));
        parked("minecraft:wolf",NEW,OLD,"{Leash:{UUID:[I;1,2,3,4]}}");
        parked("minecraft:wolf",NEW,OLD,"{Leash:{X:3,Y:-1,Z:-4}}");
        equal(false,project("minecraft:wolf",OLD,NEW,"{OwnerUUID:'',Leashed:0b}").has("Owner"));
    }

    public static void main(String[] args) throws Exception {
        horses();
        splitMobs();
        pets();
        equal("3b",project("minecraft:sheep",OLD,NEW,"{Color:3b,Sheared:1b}").raw("Color"));
        equal("1b",project("minecraft:pig",NEW,OLD,"{Saddle:1b}").raw("Saddle"));
        equal("1b",project("minecraft:creeper",OLD,NEW,"{powered:1b}").raw("powered"));
        equal(6,project("minecraft:magma_cube",OLD,NEW,"{Size:6}").integer("Size",0));
    }
}
