package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class Phase2FunctionalPayloadsTest {
    private static final List<String> VERSIONS = Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");
    private static final String HIVE = "minecraft:beehive", COMMAND = "minecraft:command_block";

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }

    private static void spawners() throws Exception {
        String common = "{id:'minecraft:mob_spawner',Delay:-1s,MinSpawnDelay:8s,MaxSpawnDelay:44s,SpawnCount:3s,"
                + "MaxNearbyEntities:4s,RequiredPlayerRange:20s,SpawnRange:5s,EntityId:'EntityHorse',SpawnPotentials:["
                + "{Type:'PigZombie',Properties:{},Weight:7},{Type:'MushroomCow',Properties:{},Weight:9},"
                + "{Type:'WitherBoss',Properties:{},Weight:3},{Type:'Giant',Properties:{},Weight:2},"
                + "{Type:'EnderDragon',Properties:{},Weight:1}]}";
        SnbtFields original = SnbtFields.parse(common);
        for (String intermediate : VERSIONS) {
            SnbtFields projected = SpawnerPayloads.project(original, "1.7.10", intermediate);
            if (projected == null) throw new AssertionError("Spawner rejected in " + intermediate);
            for (String key : Arrays.asList("Delay", "MinSpawnDelay", "MaxSpawnDelay", "SpawnCount",
                    "MaxNearbyEntities", "RequiredPlayerRange", "SpawnRange")) equal(original.raw(key), projected.raw(key));
            for (String target : VERSIONS) {
                SnbtFields twice = SpawnerPayloads.project(projected, intermediate, target);
                if (twice == null) throw new AssertionError("Spawner rejected in " + intermediate + " to " + target);
                if ("1.7.10".equals(target)) equal("EntityHorse", twice.get("EntityId"));
                else if ("1.12.2".equals(target) || "1.16.5".equals(target)) equal("minecraft:horse", twice.compound("SpawnData").get("id"));
                else equal("minecraft:horse", twice.compound("SpawnData").compound("entity").get("id"));
                List<String> entries = SnbtFields.list(twice.raw("SpawnPotentials"));
                equal(5, entries.size());
                SnbtFields pigman = SnbtFields.parse(entries.get(0));
                if ("1.7.10".equals(target)) equal("PigZombie", pigman.get("Type"));
                else if ("1.12.2".equals(target)) equal("minecraft:zombie_pigman", pigman.compound("Entity").get("id"));
                else if ("1.16.5".equals(target)) equal("minecraft:zombified_piglin", pigman.compound("Entity").get("id"));
                else equal("minecraft:zombified_piglin", pigman.compound("data").compound("entity").get("id"));
                equal(7, pigman.integer(pigman.has("Weight") ? "Weight" : "weight", 0));
            }
        }
        SnbtFields custom = SnbtFields.parse("{SpawnData:{entity:{id:'minecraft:horse',Variant:1}},SpawnPotentials:[]}");
        equal(null, SpawnerPayloads.project(custom, "1.20.1", "1.18.2"));
        equal(custom.toString(), SpawnerPayloads.project(custom, "1.20.1", "1.20.1").toString());
        for (String raw : Arrays.asList("{SpawnData:{entity:{id:'minecraft:bee'}},SpawnPotentials:[]}",
                "{SpawnData:{entity:{id:'mod:horse'}},SpawnPotentials:[]}", "{SpawnPotentials:[]}",
                "{Delay:40000s,EntityId:'Pig'}", "{EntityId:'Pig',SpawnPotentials:[{Type:'Pig',Weight:0}]}",
                "{EntityId:'Pig',SpawnPotentials:[{Type:'Pig',Properties:{Age:5},Weight:1}]}"))
            equal(null, SpawnerPayloads.project(SnbtFields.parse(raw), "1.20.1", "1.7.10"));
        SnbtFields bee = SnbtFields.parse("{SpawnData:{entity:{id:'minecraft:bee'}},SpawnPotentials:[]}");
        equal("minecraft:bee", SpawnerPayloads.project(bee, "1.20.1", "1.16.5").compound("SpawnData").get("id"));
    }

    private static void beehives() throws Exception {
        String valid = "{id:'minecraft:beehive',FlowerPos:{X:3,Y:71,Z:-5},Bees:[{EntityData:{id:'minecraft:bee',HasNectar:1b,"
                + "HasStung:0b,FlowerPos:{X:5,Y:72,Z:12},AngryAt:[I;3,4,5,6],Age:-10},TicksInHive:30,MinOccupationTicks:600}]}";
        SnbtFields hive = SnbtFields.parse(valid);
        for (String source : VERSIONS.subList(2, 5)) for (String target : VERSIONS) {
            SnbtFields result = Phase2FunctionalPayloads.project(HIVE, hive, source, target);
            equal(VERSIONS.indexOf(target) < 2 ? null : hive.toString(), result == null ? null : result.toString());
        }
        for (String raw : Arrays.asList(valid.replace("minecraft:bee'", "minecraft:cod'"), valid.replace("TicksInHive:30", "TicksInHive:-1"),
                valid.replace("Z:-5", "Z:-5s"), valid.replace("Age:-10", "Passengers:[{id:'minecraft:pig'}]"),
                valid.replace("[I;3,4,5,6]", "[I;3,4]"), valid.replace("HasNectar:1b", "HasNectar:7b"))) {
            SnbtFields payload = SnbtFields.parse(raw);
            equal(null, Phase2FunctionalPayloads.project(HIVE, payload, "1.16.5", "1.20.1"));
            equal(payload.toString(), Phase2FunctionalPayloads.project(HIVE, payload, "1.16.5", "1.16.5").toString());
        }
    }

    private static void commands() throws Exception {
        String body = "{id:'minecraft:command_block',Command:'say hello',CustomName:'Relay',TrackOutput:1b,SuccessCount:2,LastOutput:'\"Hello\"'}";
        SnbtFields oldest = SnbtFields.parse(body);
        for (String intermediate : VERSIONS) {
            SnbtFields projected = Phase2FunctionalPayloads.project(COMMAND, oldest, "1.7.10", intermediate);
            equal("say hello", projected.get("Command"));
            equal(2, projected.integer("SuccessCount", 0));
            equal(VERSIONS.indexOf(intermediate) < 2 ? "Relay" : "{\"text\":\"Relay\"}", projected.get("CustomName"));
            equal(("1.7.10".equals(intermediate)) ? "\"Hello\"" : "{\"text\":\"Hello\"}", projected.get("LastOutput"));
            SnbtFields back = Phase2FunctionalPayloads.project(COMMAND, projected, intermediate, "1.7.10");
            for (String key : oldest.keys()) equal(oldest.get(key), back.get(key));
        }
        String modern = "{id:'minecraft:command_block',Command:'say hello',CustomName:'{\"text\":\"Relay\"}',"
                + "TrackOutput:1b,powered:0b,auto:0b,conditionMet:0b,UpdateLastExecution:1b,LastExecution:30L}";
        SnbtFields latest = SnbtFields.parse(modern);
        equal(null, Phase2FunctionalPayloads.project(COMMAND, latest, "1.20.1", "1.7.10"));
        equal("30L", Phase2FunctionalPayloads.project(COMMAND, latest, "1.20.1", "1.12.2").raw("LastExecution"));
        for (String raw : Arrays.asList(modern.replace("LastExecution:30L", "UnknownField:1b"),
                modern.replace("auto:0b", "auto:1b").replace(",LastExecution:30L", ""),
                modern.replace("\"text\":\"Relay\"", "\"text\":\"Relay\",\"color\":\"red\"").replace(",LastExecution:30L", "")))
            equal(null, Phase2FunctionalPayloads.project(COMMAND, SnbtFields.parse(raw), "1.20.1", "1.7.10"));
    }

    public static void main(String[] args) throws Exception {
        spawners();
        beehives();
        commands();
    }
}
