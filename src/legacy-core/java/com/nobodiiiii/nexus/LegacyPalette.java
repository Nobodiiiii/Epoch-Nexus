package com.nobodiiiii.nexus;

import com.google.gson.*;
import com.nobodiiiii.nexus.bridge.BlockContext;
import com.nobodiiiii.nexus.bridge.BlockSemantics;
import com.nobodiiiii.nexus.bridge.SnbtFields;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Vanilla palette IDs are read only from the owning registry. Numeric mod IDs never cross a save boundary. */
final class LegacyPalette {
    record State(String name, Map<String,String> properties, String nativeName, int metadata) {
        State(String name,Map<String,String> properties) { this(name,properties,"",-1); }
        String text() { return BlockSemantics.state(name, properties); }

        static State parse(String text) throws IOException {
            var fields = SnbtFields.parse(text);
            if (fields.has("NexusContextRequired")) throw new IOException("缺少迁移方块的原生邻域");
            return new State(fields.get("Name"), BlockSemantics.properties(fields));
        }
    }

    private static final Map<Integer,State> STATES = new HashMap<>();
    private static final Map<Integer,String> ITEM_ALIASES = new HashMap<>();
    private static final Map<String,Integer> ITEMS = new HashMap<>();
    private static final Map<String,List<Integer>> BLOCKS = new HashMap<>();
    static {
        try (var input = LegacyPalette.class.getResourceAsStream("/assets/epoch_nexus/legacy-blockstates.json")) {
            var data = new JsonParser().parse(new InputStreamReader(Objects.requireNonNull(input), StandardCharsets.UTF_8)).getAsJsonObject();
            for (var entry : data.entrySet()) {
                int value = Integer.parseInt(entry.getKey());
                var state = entry.getValue().getAsJsonObject();
                var props = new TreeMap<String,String>();
                if (state.has("Properties")) state.getAsJsonObject("Properties").entrySet()
                    .forEach(e -> props.put(e.getKey(), e.getValue().getAsString()));
                String name = state.get("Name").getAsString();
                ITEMS.putIfAbsent(name,value);
                State block = new State(name, Collections.unmodifiableMap(props));
                // Item damage and world states use different names. Normalize the block
                // spelling once, including entries with no original property compound.
                if (!BlockSemantics.alias(name).equals(name)) {
                    ITEM_ALIASES.put(value,name);
                    var canonical = State.parse(BlockSemantics.normalize(block.text()));
                    block = new State(canonical.name(),Collections.unmodifiableMap(canonical.properties()));
                }
                STATES.put(value,block);
                BLOCKS.computeIfAbsent(block.name(), key -> new ArrayList<>()).add(value);
            }
        } catch (IOException failed) { throw new ExceptionInInitializerError(failed); }
    }

    static State raw(int code) throws IOException {
        var result = STATES.get(code);
        if (result == null) throw new IOException("此方块状态在原生映射表中不存在 " + (code >> 4) + "/" + (code & 15));
        return result;
    }

    static State capture(int code, int x, int y, int z, BlockContext.Lookup world) throws IOException {
        var state = raw(code);
        if (state.properties().isEmpty()) return state;
        return State.parse(BlockContext.resolve(state.text(), x, y, z, world));
    }

    static int item(String name) {
        return ITEMS.getOrDefault(name,-1);
    }

    static String itemName(int code) throws IOException {
        return ITEM_ALIASES.getOrDefault(code,raw(code).name());
    }

    static Map<String,Set<String>> schema(String name) {
        var states = BLOCKS.get(name);
        if (states == null) return null;
        var schema = new TreeMap<String,Set<String>>();
        for (int id : states) STATES.get(id).properties().forEach((key,value) ->
            schema.computeIfAbsent(key,k -> new TreeSet<>()).add(value));
        return schema;
    }

    static int project(State source) throws IOException {
        return project(source,code -> true);
    }

    static int project(State source,java.util.function.IntPredicate supported) throws IOException {
        var value = State.parse(BlockSemantics.legacy(source.text()));
        for (int code : BLOCKS.getOrDefault(value.name(), List.of())) {
            if (BlockSemantics.matches(value.name(), value.properties(), raw(code).properties())
                    && supported.test(code)) return code;
        }
        throw new IOException("此原生版本没有对应方块状态 " + value.name() + value.properties());
    }

    private LegacyPalette() {}
}
