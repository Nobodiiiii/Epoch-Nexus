package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ActorNbtTest {
    private static WorldObjects.Actor cow(String version,String payload) {
        WorldObjects.Actor cow=new WorldObjects.Actor();
        cow.version=version; cow.type="minecraft:cow"; cow.payload=payload; return cow;
    }

    private static void horseAttributes(String legacyVersion) throws Exception {
        WorldObjects.Actor horse=new WorldObjects.Actor();
        horse.type="minecraft:horse";
        horse.version="1.20.1";
        horse.payload="{Attributes:[{Name:'minecraft:horse.jump_strength',Base:0.75d},"
                +"{Name:'minecraft:generic.attack_knockback',Base:2d},"
                +"{Name:'forge:block_reach',Base:8d,Modifiers:[{UUID:[I;1,-2,3,-4],Amount:1d}]}]}";
        ActorNbt toOld=new ActorNbt(horse,legacyVersion);
        String translated=SnbtFields.parse(toOld.input()).raw("Attributes");
        if(!translated.contains("horse.jumpStrength") || !translated.contains("generic.reachDistance"))
            throw new AssertionError("Attributes must be translated to native legacy names");
        String observed="{Attributes:[{Name:'horse.jumpStrength',Base:0.75d}]}";
        String required=toOld.expected(toOld.input(),observed);
        if(required.contains("attack_knockback") || required.contains("reachDistance"))
            throw new AssertionError("Unsupported attributes must be carried");
        SnbtFields saved=SnbtFields.parse(observed.replace("0.75d","0.9d"));
        SnbtFields forge=new SnbtFields();
        forge.put(ActorNbt.CARRY,toOld.remainder());
        saved.raw("ForgeData",forge.toString());
        horse.version=legacyVersion;
        horse.payload=saved.toString();
        ActorNbt toNew=new ActorNbt(horse,"1.20.1");
        String returned=SnbtFields.parse(toNew.input()).raw("Attributes");
        SnbtFields jump=SnbtFields.parse(SnbtFields.list(returned).get(0));
        if(!"minecraft:horse.jump_strength".equals(jump.get("Name")) || !"0.9d".equals(jump.raw("Base"))
                || !returned.contains("minecraft:generic.attack_knockback") || !returned.contains("forge:block_reach")
                || !returned.contains("[I;1,-2,3,-4]") || toNew.remainder()!=null)
            throw new AssertionError("Keep the legacy jump edit and restore the original unsupported attributes");
    }

    private static void editedFieldsRetireArchivedPredecessors() throws Exception {
        SnbtFields payload=SnbtFields.parse("{Health:6f,NoGravity:0b,"
                +"Attributes:[{Name:'minecraft:generic.attack_knockback',Base:3d},"
                +"{Name:'forge:reach_distance',Base:5d}]}");
        SnbtFields data=new SnbtFields();
        data.put(ActorNbt.CARRY,"{'1.20.1':{NoGravity:1b,"
                +"'@attr/minecraft:generic.attack_knockback':{Name:'minecraft:generic.attack_knockback',Base:2d},"
                +"'@attr/forge:block_reach':{Name:'forge:block_reach',Base:8d}},"
                +"'1.7.10':{AttackTime:7s}}");
        payload.raw("ForgeData",data.toString());
        ActorNbt returned=new ActorNbt(cow("1.18.2",payload.toString()),"1.20.1");
        SnbtFields live=SnbtFields.parse(returned.input());
        SnbtFields remaining=SnbtFields.parse(returned.remainder());
        SnbtFields attribute=SnbtFields.parse(SnbtFields.list(live.raw("Attributes")).get(0));
        if (!"0b".equals(live.raw("NoGravity")) || !"3d".equals(attribute.raw("Base"))
                || SnbtFields.list(live.raw("Attributes")).size()!=2
                || remaining.has("1.20.1") || !remaining.has("1.7.10"))
            throw new AssertionError("Keep the live values and retire only their resolved archival version");

        live.remove("NoGravity");
        live.remove("Attributes");
        data.put(ActorNbt.CARRY,returned.remainder());
        live.raw("ForgeData",data.toString());
        SnbtFields reloaded=SnbtFields.parse(new ActorNbt(cow("1.20.1",live.toString()),"1.20.1").input());
        if (reloaded.has("NoGravity") || reloaded.has("Attributes"))
            throw new AssertionError("Deleted live values must not make old archived values reappear");
    }

    public static void main(String[] args) throws Exception {
        String modern="{Health:6.5f,Rotation:[375.5f,0.0f],Brain:{memories:{}},ForgeData:{OtherMod:3},"
                +"Attributes:[{Name:'minecraft:generic.follow_range',Base:16d,Modifiers:[{UUID:[I;1,-2,3,-4]}]},"
                +"{Name:'forge:entity_gravity',Base:0.08d}]}";
        ActorNbt toOld=new ActorNbt(cow("1.20.1",modern),"1.7.10");
        SnbtFields legacy=SnbtFields.parse(toOld.input());
        if (!"6.5f".equals(legacy.raw("HealF")) || !"7s".equals(legacy.raw("Health"))
                || !legacy.raw("Attributes").contains("UUIDLeast")) throw new AssertionError("Legacy living NBT");
        String range=SnbtFields.list(legacy.raw("Attributes")).get(0);
        legacy.raw("Attributes","["+range+"]");legacy.remove("Brain");legacy.raw("Rotation","[15.5f,0.0f]");
        SnbtFields required=SnbtFields.parse(toOld.expected(toOld.input(),legacy.toString()));
        if (required.has("Brain") || required.has("Rotation") || required.raw("Attributes").contains("gravity"))
            throw new AssertionError("Parked fields or equivalent wrapped angle");
        SnbtFields data=legacy.compound("ForgeData");
        data.put(ActorNbt.CARRY,toOld.remainder());legacy.raw("ForgeData",data.toString());
        legacy.raw("HealF","4.0f");legacy.raw("Health","4s");
        ActorNbt toNew=new ActorNbt(cow("1.7.10",legacy.toString()),"1.20.1");
        SnbtFields back=SnbtFields.parse(toNew.input());
        if (!"4.0f".equals(back.raw("Health")) || back.has("HealF") || !back.has("Brain")
                || !back.raw("Attributes").contains("forge:entity_gravity") || !back.raw("Attributes").contains("[I;1,-2,3,-4]")
                || back.compound("ForgeData").integer("OtherMod",0)!=3 || toNew.remainder()!=null)
            throw new AssertionError("Source-only fields must coexist with the destination health change");
        // A spawn egg writes zombie-specific state which 1.12 omits even after a successful native load.
        WorldObjects.Actor zombie=new WorldObjects.Actor();
        zombie.type="minecraft:zombie";zombie.version="1.20.1";
        zombie.payload="{Health:18.08f,IsBaby:0b,CanBreakDoors:0b,DrownedConversionTime:73,InWaterTime:612,"
                +"Attributes:[{Base:0.0485699254015671d,Name:'minecraft:zombie.spawn_reinforcements'}]}";
        ActorNbt oldZombie=new ActorNbt(zombie,"1.12.2");
        SnbtFields observed=SnbtFields.parse(oldZombie.input());
        if(!observed.raw("Attributes").contains("zombie.spawnReinforcements"))throw new AssertionError("Reinforcement attribute");
        observed.remove("DrownedConversionTime");observed.remove("InWaterTime");observed.remove("IsBaby");
        SnbtFields verified=SnbtFields.parse(oldZombie.expected(oldZombie.input(),observed.toString()));
        if(verified.has("DrownedConversionTime") || verified.has("IsBaby") || !verified.has("Health") || !verified.has("CanBreakDoors"))
            throw new AssertionError("Lossless fallback must still verify supported native fields");
        SnbtFields juvenile=SnbtFields.parse(oldZombie.input());
        juvenile.raw("IsBaby","1b");
        SnbtFields checkedJuvenile=SnbtFields.parse(oldZombie.expected(juvenile.toString(),observed.toString()));
        if (!"1b".equals(checkedJuvenile.raw("IsBaby")))
            throw new AssertionError("A missing native baby flag must fail age verification");
        SnbtFields forge=new SnbtFields();forge.put(ActorNbt.CARRY,oldZombie.remainder());
        observed.raw("ForgeData",forge.toString());observed.raw("Health","12.0f");
        zombie.version="1.12.2";zombie.payload=observed.toString();
        SnbtFields returned=SnbtFields.parse(new ActorNbt(zombie,"1.20.1").input());
        if(returned.integer("InWaterTime",-1)!=612 || returned.integer("DrownedConversionTime",-1)!=73
                || !returned.raw("Health").equals("12.0f") || !returned.raw("Attributes").contains("minecraft:zombie.spawn_reinforcements"))
            throw new AssertionError("Zombie return lost a timer, health change or reinforcement attribute");
        WorldObjects.Actor fox=new WorldObjects.Actor();
        fox.type="minecraft:fox";fox.version="1.20.1";
        fox.payload="{Health:8f,Sitting:1b,OwnerUUID:'protected'}";
        ActorNbt olderMob=new ActorNbt(fox,"1.16.5");
        SnbtFields foxCheck=SnbtFields.parse(olderMob.expected(fox.payload,"{Health:8f}"));
        if(foxCheck.has("Sitting") || !foxCheck.has("OwnerUUID") || !olderMob.remainder().contains("Sitting"))
            throw new AssertionError("Species fields must be retained while ownership remains mandatory");
        WorldObjects.Actor oldDrop=new WorldObjects.Actor();
        oldDrop.version="1.12.2";oldDrop.type="minecraft:item";
        oldDrop.payload="{Health:5s,Age:17s,PickupDelay:8s,Item:{id:'minecraft:sapling',Count:11b,Damage:0s}}";
        expectParkedDrop(oldDrop,"1.20.1");
        oldDrop.item="{id:'minecraft:oak_sapling',Count:11b}";
        SnbtFields item=SnbtFields.parse(new ActorNbt(oldDrop,"1.20.1").item);
        if (!"minecraft:oak_sapling".equals(item.get("id")) || item.integer("Count",0)!=11 || item.has("Damage"))
            throw new AssertionError("Captured dropped stack lost its identity or count");
        droppedItemTimers();
        horseAttributes("1.7.10");
        horseAttributes("1.12.2");
        editedFieldsRetireArchivedPredecessors();
    }

    private static void droppedItemTimers() throws Exception {
        WorldObjects.Actor drop=new WorldObjects.Actor();
        drop.type="Item";
        drop.version="1.7.10";
        drop.payload="{Health:-1s,Age:17s,Lifespan:7000,PickupDelay:40,Item:{id:280s,Count:5b,Damage:0s}}";
        drop.item="{id:'minecraft:stick',Count:5b}";
        SnbtFields upgraded=SnbtFields.parse(new ActorNbt(drop,"1.12.2").input());
        if (!"40s".equals(upgraded.raw("PickupDelay")) || !"255s".equals(upgraded.raw("Health")))
            throw new AssertionError("1.7 drop pickup or unsigned health changed on upgrade");

        drop.type="minecraft:item";
        drop.version="1.16.5";
        drop.payload="{Health:5s,Age:-32768s,PickupDelay:32767s,Item:{id:'minecraft:stick',Count:5b}}";
        expectParkedDrop(drop,"1.7.10");
        drop.payload="{Health:5s,Age:17s,PickupDelay:0s,Owner:[I;1,2,3,4],Thrower:[I;4,3,2,1]}";
        expectParkedDrop(drop,"1.12.2");
        expectParkedDrop(drop,"1.20.1");
        if (!SnbtFields.parse(new ActorNbt(drop,"1.18.2").input()).has("Owner"))
            throw new AssertionError("Compatible UUID owner was lost");

        drop.payload="{Health:5s,Age:17s,PickupDelay:0s,Thrower:[I;4,3,2,1],"
                + "ForgeData:{NexusActorFieldsV1:'{\"1.20.1\":{PickupDelay:90s,Owner:[I;1,2,3,4]}}'}}";
        ActorNbt live=new ActorNbt(drop,"1.20.1");
        SnbtFields after=SnbtFields.parse(live.input());
        if (after.has("Owner") || !after.has("Thrower") || after.integer("PickupDelay",-1)!=0 || live.remainder()!=null)
            throw new AssertionError("An obsolete archive superseded the current delay or removed owner");
    }

    private static void expectParkedDrop(WorldObjects.Actor drop,String target) throws Exception {
        try {
            new ActorNbt(drop,target);
            throw new AssertionError("Unsupported native dropped item was activated in " + target);
        } catch (IOException expected) { }
    }
}
