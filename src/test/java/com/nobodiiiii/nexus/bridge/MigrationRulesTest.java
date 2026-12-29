package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static com.nobodiiiii.nexus.bridge.MigrationRules.*;

public final class MigrationRulesTest {
    private static final String STONE = "minecraft:stone", SLATE = "minecraft:deepslate";
    private static final State SLAB = new State(SLATE,Map.of("axis","y"));
    private static final Environment OLD = new Environment("1.7.10","Forge",Map.of("old","2.0"));
    private static final Environment NEW = new Environment("1.20.1","Forge",Map.of("modern","4.0"));
    private static final String PACK = """
        {
          "schema": 2, "id": "sample:rocks", "allowLossy": true,
          "identities": {
            "sample:marble": [
              {"version":"1.7.10","block":"old:stone","meta":3,"modVersion":"2.0"},
              {"version":"1.20.1","block":"modern:white_marble","loader":"Forge"}
            ]
          },
          "rules": [
            {"id":"sample:stone","priority":100,"mode":"fallback","safety":"lossy",
             "from":{"version":"1.20.1","block":"minecraft:deepslate"},
             "to":{"version":"1.7.10","block":"minecraft:stone","meta":0},
             "drop":{"axis":["x","y","z"]},"loss":["block_identity","property.axis"]},
            {"id":"sample:keep","mode":"retain","from":{"version":"1.20.1","block":"minecraft:deepslate"},
             "when":{"axis":"z"},"to":{"version":"1.7.10"}},
            {"id":"sample:turf","mode":"override","safety":"lossy",
             "from":{"version":"1.20.1","block":"minecraft:dirt"},
             "to":{"version":"1.7.10","block":"old:turf","meta":2},"loss":["block_identity"]}
          ]
        }
        """;

    private static final class Registry implements MigrationRules.Registry<State> {
        int calls;
        public State construct(State s) {
            calls++;
            return s.block().equals(SLATE) || s.block().equals("old:turf") ? null : s;
        }
    }

    public static void main(String[] args) throws Exception {
        vanillaStates();
        var directory = Files.createTempDirectory("terrain-rules-");
        try { test(directory); }
        finally { TestFiles.deleteTree(directory); }
        System.out.println("PASS metadata, mod identities, state guards, direction, priorities, native refusal, loss policy and atomic reload");
    }

    private static void vanillaStates() throws Exception {
        var rules=CompatibilityRules.builtins().migrations;
        var trials=new Environment("1.21.1","NeoForge",Map.of());
        var schemas=Map.of(
            "minecraft:short_grass",Map.<String,Set<String>>of(),
            "minecraft:grass_block",Map.of("snowy",Set.of("true","false")),
            "minecraft:oak_leaves",Map.of("distance",Set.of("1","2","3","4","5","6","7"),
                "persistent",Set.of("true","false"),"waterlogged",Set.of("true","false")),
            "minecraft:iron_bars",Map.of("north",Set.of("true","false"),"waterlogged",Set.of("true","false")),
            "minecraft:barrier",Map.of("waterlogged",Set.of("true","false")));
        MigrationRules.Registry<State> modern=new MigrationRules.Registry<>() {
            public Map<String,Set<String>> schema(String id) { return schemas.get(id); }
            public State construct(State state) {
                var schema=schema(state.block());
                if (schema==null || !schema.keySet().equals(state.properties().keySet())) return null;
                return state.properties().entrySet().stream().allMatch(e -> schema.get(e.getKey()).contains(e.getValue())) ? state : null;
            }
        };
        var toModern=rules.bind(OLD,trials,modern);
        var turf=new State("minecraft:grass_block",Map.of("snowy","true"));
        check(toModern.resolve(new State("minecraft:grass",Map.of(),0),turf).output().equals(turf));
        var plant=toModern.resolve(new State("minecraft:tallgrass",Map.of(),1),new State("minecraft:grass",Map.of()));
        check(plant.outcome()==Outcome.EQUIVALENT && plant.output().block().equals("minecraft:short_grass"));
        var dry=toModern.resolve(new State("minecraft:leaves",Map.of(),4),
            new State("minecraft:oak_leaves",Map.of("distance","3","persistent","true")));
        check(dry.outcome()==Outcome.EQUIVALENT && dry.losses().isEmpty()
            && dry.output().properties().equals(Map.of("distance","3","persistent","true","waterlogged","false")));
        check(toModern.resolve(new State("minecraft:oak_leaves",Map.of("persistent","true"))).retained());
        check(toModern.resolve(new State("minecraft:oak_leaves",Map.of("persistent","true","distance","8"))).retained());
        check(toModern.resolve(new State("minecraft:iron_bars",Map.of("bad","true"))).retained());
        check(toModern.resolve(new State("minecraft:iron_bars",Map.of("north","false"))).outcome()==Outcome.EQUIVALENT);
        var barrier=new State("minecraft:barrier",Map.of());
        var upgraded=rules.bind(NEW,trials,modern).resolve(barrier);
        check(upgraded.nativeState().properties().equals(Map.of("waterlogged","false")));
        MigrationRules.Registry<State> previous=new MigrationRules.Registry<>() {
            public State construct(State state) { return barrier.equals(state) ? state : null; }
            public Map<String,Set<String>> schema(String id) { return id.equals(barrier.block()) ? Map.of() : null; }
        };
        var back=rules.bind(trials,NEW,previous);
        check(back.resolve(upgraded.output()).output().equals(barrier));
        check(back.resolve(new State(barrier.block(),Map.of("waterlogged","true"))).retained());
        check(back.resolve(new State(barrier.block(),Map.of("waterlogged","false","extra","0"))).retained());
        check(back.resolve(new State("example:barrier",Map.of("waterlogged","false"))).retained());
        System.out.println("PASS native name changes, dry state completion, unsupported properties and water source preservation");
    }

    private static void test(Path directory) throws Exception {
        Path file = directory.resolve("pack.json");
        Files.writeString(file,PACK);
        var published = CompatibilityRules.reload(directory);
        var rules = published.migrations;
        check(rules.declared("1.20.1","1.7.10",SLATE) && rules.packs().contains("sample:rocks"));
        var reg = new Registry();
        var mapping = rules.bind(NEW,OLD,reg);
        var mapped = mapping.resolve(SLAB);
        check(mapped.outcome() == Outcome.LOSSY && mapped.output().equals(new State(STONE,Map.of(),0))
            && mapped.losses().contains("property.axis") && mapped.rule().equals("sample:stone"));
        int calls = reg.calls;
        for (int i=0; i<65536; i++) check(mapping.resolve(SLAB) == mapped);
        check(reg.calls == calls);
        check(mapping.resolve(new State(SLATE,Map.of("axis","z"))).reason().equals("explicit_retain"));
        check(mapping.resolve(new State(SLATE,Map.of("axis","q"))).retained());
        check(mapping.resolve(new State(SLATE,Map.of("axis","x","extra","true"))).retained());
        check(mapping.resolve(new State("minecraft:dirt",Map.of())).reason().equals("unavailable_target"));
        check(mapping.resolve(new State("modern:unknown",Map.of())).retained());
        var marble = new State("modern:white_marble",Map.of());
        var old = mapping.resolve(marble);
        check(old.outcome() == Outcome.EQUIVALENT && old.nativeState().meta() == 3);
        var reverse = rules.bind(OLD,NEW,reg);
        check(reverse.resolve(old.output()).output().equals(marble));
        check(reverse.resolve(new State("old:stone",Map.of(),2)).retained());
        check(reverse.resolve(mapped.output(),new State(STONE,Map.of())).outcome() == Outcome.EXACT);
        check(rules.bind(NEW,new Environment("1.7.10","Forge",Map.of("old","3.0")),reg).resolve(marble).retained());
        check(rules.bind(NEW,OLD,state -> null).resolve(marble).reason().equals("unavailable_target"));
        check(rules.bind(NEW,OLD,state -> state).resolve(SLAB).outcome() == Outcome.EXACT);
        Files.writeString(file,PACK.replace("\"x\",\"y\",\"z\"","\"z\",\"x\",\"y\""));
        check(CompatibilityRules.reload(directory).migrations.fingerprint().equals(rules.fingerprint()));
        Files.writeString(file,PACK.replace("true","false"));
        var disabled = reloadAfterCompletion(directory, CompletableFuture.completedFuture(published)).migrations;
        check(!disabled.fingerprint().equals(rules.fingerprint()));
        check(disabled.bind(NEW,OLD,reg).resolve(SLAB).reason().equals("lossy_disabled"));
        check(disabled.bind(NEW,OLD,reg).resolve(new State("minecraft:dirt",Map.of())).reason().equals("lossy_disabled"));
        check(mapping.resolve(SLAB) == mapped);
        for (String invalid : List.of(
            PACK.replace("100","1.5"),PACK.replace("true","1"),PACK.replace("true","true,\"allowLossy\":false"),
            PACK.replace("property.axis","property.other"),PACK.replace("block_identity","wrong"),
            PACK.replace("3,\"modVersion","16,\"modVersion"),PACK.replace("modern:white_marble","42"),
            PACK.replace("sample:keep","sample:stone"),PACK.replace("sample:marble","sample:turf"),
            PACK.replace("sample:marble\": [","sample:marble\": [{\"block\":\"old:stone\",\"version\":\"1.7.10\",\"meta\":1},"),
            PACK.replace("\"axis\":[","\"axis\":[],\"axis\":["),
            PACK.replace("\"rules\": [","\"script\":\"x\",\"rules\": ["))) {
            Files.writeString(file,invalid);
            reject(directory);
            check(CompatibilityRules.load(directory).migrations == disabled);
        }
        Files.writeString(file,PACK);
        var extra = directory.resolve("another.json");
        String other = """
            {"schema":2,"id":"sample:other","rules":[
              {"id":"sample:alt","mode":"fallback","priority":100,"safety":"lossy",
               "from":{"version":"1.20.1","block":"minecraft:deepslate"},
               "to":{"version":"1.7.10","block":"old:stone","meta":8},
               "drop":{"axis":["y"]},"loss":["property.axis","block_identity"]}
            ]}
            """;
        Files.writeString(extra,other);
        reject(directory);
        Files.writeString(extra,other.replace("100","99"));
        var previousFailure = new CompletableFuture<CompatibilityRules>();
        previousFailure.completeExceptionally(new IOException("previous invalid pack"));
        check(reloadAfterCompletion(directory, previousFailure).migrations.bind(NEW,OLD,reg).resolve(SLAB).rule().equals("sample:stone"));
        String pair = """
            {"schema":2,"id":"sample:property","rules":[
              {"id":"sample:east","mode":"fallback","safety":"equivalent",
               "from":{"version":"1.20.1","block":"modern:pole"},"to":{"version":"1.18.2","block":"prior:post"},
               "rename":{"axis":"side"},"values":{"side":{"x":"east","z":"south"}},"add":{"wet":"false"}},
              {"id":"sample:west","mode":"fallback","safety":"equivalent",
               "from":{"version":"1.18.2","block":"prior:post"},"to":{"version":"1.20.1","block":"modern:pole"},
               "rename":{"side":"axis"},"values":{"axis":{"east":"x","south":"z"}},"drop":{"wet":["false"]}}
            ]}
            """;
        Files.writeString(extra,pair);
        var prior = new Environment("1.18.2","Forge",Map.of());
        var props = CompatibilityRules.reload(directory).migrations;
        var pole = new State("modern:pole",Map.of("axis","x"));
        var out = props.bind(NEW,prior,reg).resolve(pole);
        check(out.nativeState().properties().equals(Map.of("side","east","wet","false")));
        check(props.bind(prior,NEW,reg).resolve(out.output()).nativeState().equals(pole));
        Files.writeString(extra,pair.replace("east\":\"x","east\":\"z"));
        reject(directory);
        var leaves = new State("minecraft:oak_leaves",Map.of("waterlogged","false"));
        MigrationRules.Registry<State> dry = new MigrationRules.Registry<>() {
            public State construct(State s) { return s.properties().isEmpty() ? s : null; }
            public Map<String,Set<String>> schema(String block) { return Map.of(); }
        };
        check(props.bind(NEW,prior,dry).resolve(leaves).outcome() == Outcome.EQUIVALENT);
        check(props.bind(NEW,prior,dry).resolve(new State(leaves.block(),Map.of("waterlogged","true"))).retained());
    }
    // Reproduce the interval after complete() wakes the caller and before the worker removes the entry.
    @SuppressWarnings("unchecked")
    private static CompatibilityRules reloadAfterCompletion(Path directory, CompletableFuture<CompatibilityRules> completed)
            throws Exception {
        var field = CompatibilityRules.class.getDeclaredField("PENDING");
        field.setAccessible(true);
        var pending = (Map<String, CompletableFuture<CompatibilityRules>>) field.get(null);
        var key = directory.toAbsolutePath().normalize().toString();
        pending.put(key, completed);
        try { return CompatibilityRules.reload(directory); }
        finally { pending.remove(key, completed); }
    }
    private static void reject(Path directory) {
        try { CompatibilityRules.reload(directory); throw new AssertionError("bad rule pack accepted"); }
        catch (IOException expected) { /* last published generation stays usable */ }
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
