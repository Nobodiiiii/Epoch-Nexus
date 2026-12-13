package com.nobodiiiii.nexus.bridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

public final class PlayerCompatibilityTest {
    private static void check(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }

    private static void modeAndSpawn() throws Exception {
        String original="{playerGameType:3,abilities:{flying:1b,mayfly:1b},SpawnX:10,SpawnY:70,SpawnZ:8,"
                +"SpawnForced:1b,SpawnDimension:'minecraft:the_nether',SpawnAngle:30f}";
        SnbtFields modern=SnbtFields.parse(PlayerCompatibility.projectPlayer(original,true,true));
        check(modern.get("SpawnDimension").equals("minecraft:the_nether") && modern.raw("SpawnAngle").equals("30f"),"Modern respawn anchor changed");
        String legacy=PlayerCompatibility.projectPlayer(original,false,false);
        SnbtFields old=SnbtFields.parse(legacy);
        check(old.integer("playerGameType",0)==1 && old.compound("abilities").integer("flying",0)==1
                && !old.has("SpawnX") && !old.has("SpawnDimension"),"Legacy projection contains unsupported mode or spawn");
        WorldExtras.Carry carry=carry(original,legacy);
        SnbtFields restored=SnbtFields.parse(PlayerCompatibility.restorePlayer(legacy,carry,105,false));
        check(restored.integer("playerGameType",0)==3 && restored.get("SpawnDimension").equals("minecraft:the_nether")
                && restored.integer("SpawnX",0)==10,"Unchanged legacy witness did not restore");
        old.number("playerGameType",0);
        old.put("SpawnDimension","minecraft:overworld");old.number("SpawnX",42);
        restored=SnbtFields.parse(PlayerCompatibility.restorePlayer(old.toString(),carry,105,false));
        check(restored.integer("playerGameType",-1)==0 && restored.integer("SpawnX",0)==42
                && !restored.has("SpawnAngle"),"A new mode or bed was overwritten");
        String end=original.replace("minecraft:the_nether","minecraft:the_end");
        check(SnbtFields.parse(PlayerCompatibility.projectPlayer(end,true,true)).get("SpawnDimension").equals("minecraft:the_end"),
                "Modern End respawn was lost");
    }

    private static void inventory() throws Exception {
        String main="{Slot:0b,id:'minecraft:stick',Count:1b}";
        String offhand="{Slot:-106b,id:'minecraft:shield',Count:1b,tag:{Damage:3}}";
        String both="["+main+","+offhand+"]";
        InventorySlots.Projection projection=InventorySlots.withoutOffhand(both);
        check(projection.inventory.equals("["+main+"]") && offhand.equals(projection.offhand),"Offhand was not archived intact");
        check(InventorySlots.withOffhand(projection.inventory,projection.offhand).equals(both),"Offhand did not survive legacy");
        try {
            InventorySlots.withoutOffhand("["+offhand+","+offhand+"]");
            throw new AssertionError("A duplicate offhand was accepted");
        } catch(IllegalArgumentException expected) { }
        check(InventorySlots.withoutOffhand("["+main+"]").offhand==null,"Clearing a supported slot created an archive");
    }

    private static WorldExtras.Carry carry(String original,String applied) {
        WorldExtras.Carry carry=new WorldExtras.Carry();
        carry.playerOriginal=original;carry.playerApplied=applied;
        carry.playerEffectWitness=UUID.randomUUID().toString();carry.playerAppliedAt=100;
        return carry;
    }

    private static void effectsAndAttributes() throws Exception {
        String infinite="{Id:'minecraft:speed',Duration:-1,Amplifier:0b,ShowIcon:0b,HiddenEffect:{Id:'minecraft:speed',Duration:32}}";
        String unavailable="{Id:'example:custom',Duration:200}";
        List<String> effects=PlayerCompatibility.projectEffects("["+infinite+","+unavailable+"]",false,text->{
            SnbtFields tag=SnbtFields.parse(text);
            return tag.get("Id").equals("minecraft:speed") && !tag.has("ShowIcon") && !tag.has("HiddenEffect") ? text : null;
        });
        check(effects.size()==1 && SnbtFields.parse(effects.get(0)).integer("Duration",0)==Integer.MAX_VALUE,"Base effect was lost");
        String unknownAttr="{Name:'example:flight',Base:3d,Modifiers:[{UUIDMost:1L,UUIDLeast:2L,Amount:1d,Operation:0}]}";
        String lostModifier="{Name:'minecraft:generic.armor',Base:2d,Modifiers:[{UUIDMost:3L,UUIDLeast:4L,Amount:1d,Operation:0}]}";
        String original="{ActiveEffects:["+infinite+","+unavailable+"],Attributes:["+unknownAttr+","+lostModifier+"]}";
        String applied="{ActiveEffects:"+effects+",Attributes:[{Name:'minecraft:generic.armor',Base:2d}]}";
        WorldExtras.Carry carry=carry(original,applied);
        String active=applied.replace("2147483647","2147483642");
        SnbtFields restored=SnbtFields.parse(PlayerCompatibility.restorePlayer(active,carry,105,false));
        check(restored.raw("ActiveEffects").contains("Duration:-1") || restored.raw("ActiveEffects").contains("\"Duration\":-1"),
                "Continuous projected effect did not regain infinite duration");
        check(restored.raw("ActiveEffects").contains("example:custom") && restored.raw("ActiveEffects").contains("HiddenEffect"),
                "Unavailable effect or hidden chain was lost");
        List<String> attributes=SnbtFields.list(restored.raw("Attributes"));
        check(attributes.size()==2 && SnbtFields.parse(attributes.get(0)).has("Modifiers")
                && SnbtFields.parse(attributes.get(1)).get("Name").equals("example:flight"),"Attributes did not regain archived values");
        String edited="{ActiveEffects:[{Id:'minecraft:speed',Duration:300,Amplifier:1b}],Attributes:[{Name:'example:flight',Base:8d},{Name:'minecraft:generic.armor',Base:4d}]}";
        restored=SnbtFields.parse(PlayerCompatibility.restorePlayer(edited,carry,105,false));
        check(!restored.raw("ActiveEffects").contains("HiddenEffect") && !restored.raw("Attributes").contains("Modifiers"),
                "Independent new effect or attribute was overwritten");
        restored=SnbtFields.parse(PlayerCompatibility.restorePlayer("{}",carry,105,true));
        check(!restored.has("ActiveEffects"),"An effect returned after milk or death");
        Path folder=Files.createTempDirectory("nexus-player-effects-");
        try {
            Path file=folder.resolve("environment.json.gz");
            WorldExtras.writeCarry(file,carry);
            WorldExtras.clearPlayerEffects(file);
            WorldExtras.forgetCarry(file);
            check(WorldExtras.playerEffectsCleared(file,WorldExtras.readCarry(file)),"Milk or death witness did not persist");
            check(!WorldExtras.playerEffectsCleared(file,carry(original,applied)),"Old effect witness cleared a new import");
        } finally {
            Files.deleteIfExists(folder.resolve("player-effects-cleared"));
            Files.deleteIfExists(folder.resolve("environment.json.gz"));
            Files.deleteIfExists(folder);
        }
    }

    private static void nativeData() throws Exception {
        SnbtFields target=SnbtFields.parse("{recipeBook:{recipes:['minecraft:bread'],toBeDisplayed:['minecraft:cake']},"
                +"BukkitValues:{keep:1},Health:5f,SpawnX:12}");
        SnbtFields portable=SnbtFields.parse("{Health:20f}");
        List<String> local=Arrays.asList("recipeBook","BukkitValues");
        SnbtFields before=target.copy();
        PlayerCompatibility.overlay(portable::has,key->target.raw(key,portable.raw(key)),target::remove);
        for(String key:local)check(before.raw(key).equals(target.raw(key)) && !PlayerCompatibility.extension(key),"Native-only player field changed: "+key);
        check(target.raw("Health").equals("20f") && !target.has("SpawnX"),"Portable fields did not take effect");
    }

    private static void latestLegacyDeath() throws Exception {
        Path folder=Files.createTempDirectory("nexus-player-death-");
        Path file=folder.resolve("environment.json.gz");
        String before="{LastDeathLocation:{dimension:'minecraft:overworld',pos:[I;1,64,2]},"
                +"ActiveEffects:[{Id:'example:unavailable',Duration:200}]}";
        WorldExtras.Carry imported=carry(before,"{}");
        try {
            WorldExtras.writeCarry(file,imported);
            WorldExtras.clearPlayerEffects(file);
            check(WorldExtras.playerDeathLocation(file,imported)==null,"Drinking milk registered a death");
            check(SnbtFields.parse(PlayerCompatibility.restorePlayer("{}",imported,105,true)).has("LastDeathLocation"),
                    "An unchanged old projection failed to retain the earlier death");
            WorldExtras.recordPlayerDeath(file,"minecraft:the_nether",-7,75,42);
            WorldExtras.forgetCarry(file);
            String death=WorldExtras.playerDeathLocation(file,WorldExtras.readCarry(file));
            SnbtFields restored=SnbtFields.parse(PlayerCompatibility.restorePlayer("{}",imported,105,false,death));
            check(SnbtFields.parse(restored.raw("LastDeathLocation")).get("dimension").equals("minecraft:the_nether")
                    && restored.raw("LastDeathLocation").contains("[I;-7,75,42]") && !restored.has("ActiveEffects"),
                    "Latest death did not replace the retained position and drop previously archived effects");
            WorldExtras.recordPlayerDeath(file,"minecraft:the_end",8,66,-9);
            check(WorldExtras.playerDeathLocation(file,imported).contains("[I;8,66,-9]"),"A second death did not supersede the first");
            check(WorldExtras.playerDeathLocation(file,carry(before,"{}"))==null,"A previous projection's death replayed after a new import");
            Files.delete(file);WorldExtras.forgetCarry(file);
            WorldExtras.recordPlayerDeath(file,"minecraft:overworld",-2,68,11);
            String first=WorldExtras.playerDeathLocation(file,null);
            check(SnbtFields.parse(PlayerCompatibility.restorePlayer("{}",null,105,false,first)).raw("LastDeathLocation")
                    .contains("[I;-2,68,11]"),"A current-world death was lost without an imported witness");
        } finally {
            WorldExtras.forgetCarry(file);
            TestFiles.deleteTree(folder);
        }
    }

    public static void main(String[] args) throws Exception {
        modeAndSpawn();inventory();effectsAndAttributes();nativeData();latestLegacyDeath();
        System.out.println("PASS player downgrade, witnessed restoration, current edits and native player data");
    }
}
