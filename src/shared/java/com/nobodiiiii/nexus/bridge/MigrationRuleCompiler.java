package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.nobodiiiii.nexus.bridge.MigrationRules.*;

/** Parse and check the entire set before publishing any author rules. */
final class MigrationRuleCompiler {
    private final Map<String,Boolean> packs = new TreeMap<>();
    private final Set<String> ids = new HashSet<>();
    private final List<Rule> rules = new ArrayList<>();
    private final Map<List<Object>,List<Rule>> conflicts = new HashMap<>();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    static JsonObject read(Reader source) throws IOException {
        var reader = new JsonReader(source);
        reader.setLenient(false);
        var value = tree(reader,0);
        if (reader.peek() != JsonToken.END_DOCUMENT || !value.isJsonObject()) throw error("Invalid rule pack");
        return value.getAsJsonObject();
    }

    private static JsonElement tree(JsonReader in, int depth) throws IOException {
        if (depth > 16) throw error("Pack nesting exceeds 16 levels");
        switch (in.peek()) {
            case BEGIN_ARRAY:
                var list = new JsonArray();
                in.beginArray();
                while (in.hasNext()) list.add(tree(in,depth+1));
                in.endArray();
                return list;
            case BEGIN_OBJECT:
                var map = new JsonObject();
                in.beginObject();
                while (in.hasNext()) {
                    var key = in.nextName();
                    if (map.has(key)) throw error("Duplicate JSON member " + key);
                    map.add(key,tree(in,depth+1));
                }
                in.endObject();
                return map;
            case BOOLEAN: return new JsonPrimitive(in.nextBoolean());
            case STRING: return new JsonPrimitive(in.nextString());
            case NUMBER:
                var n = in.nextString();
                if (!n.matches("-?[0-9]{1,10}")) throw error("Expected integer");
                return new JsonPrimitive(Long.parseLong(n));
            default: throw error("Unsupported pack token " + in.peek());
        }
    }

    void add(JsonObject root) throws IOException {
        fields(root,"schema","id","allowLossy","identities","rules");
        String pack = name(string(root,"id"));
        if (root.has("allowLossy") && (!root.get("allowLossy").isJsonPrimitive()
                || !root.get("allowLossy").getAsJsonPrimitive().isBoolean())) throw error("Expected boolean allowLossy");
        boolean allow = root.has("allowLossy") && root.get("allowLossy").getAsBoolean();
        if (packs.put(pack,allow) != null) throw error("Duplicate migration pack " + pack);
        if (root.has("identities")) for (var entry : object(root.get("identities")).entrySet()) {
            String id = unique(entry.getKey());
            var variants = new ArrayList<Endpoint>();
            var versions = new HashSet<String>();
            for (var v : array(entry.getValue())) {
                var endpoint = endpoint(object(v),false);
                if (!versions.add(endpoint.version())) throw error("Duplicate identity version " + id);
                variants.add(endpoint);
            }
            if (variants.size() < 2) throw error("Identity requires two versions " + id);
            for (var from : variants) for (var to : variants) if (from != to)
                add(new Rule(id,Tier.EQUIVALENT,0,false,true,true,from,to,
                    Map.of(),Map.of(),Map.of(),Map.of(),Map.of(),Set.of()));
        }
        if (root.has("rules")) for (var entry : array(root.get("rules"))) compile(object(entry),allow);
    }

    private void compile(JsonObject obj, boolean allow) throws IOException {
        fields(obj,"id","from","to","mode","safety","priority","when","rename","values","add","drop","loss");
        String id = unique(string(obj,"id"));
        String mode = string(obj,"mode");
        boolean retain = mode.equals("retain");
        String safety = retain ? "retain" : string(obj,"safety");
        boolean lossy = safety.equals("lossy");
        if (!retain && !lossy && !safety.equals("equivalent")) throw error("Unknown safety " + id);
        Tier tier = switch (mode) {
            case "retain" -> Tier.RETAIN;
            case "override" -> Tier.OVERRIDE;
            case "fallback" -> lossy ? Tier.LOSSY : Tier.EQUIVALENT;
            default -> throw error("Unknown mode " + id);
        };
        var from = endpoint(object(obj.get("from")),false);
        var to = endpoint(object(obj.get("to")),retain);
        if (from.version().equals(to.version())) throw error("Same-version rule " + id);
        int priority = obj.has("priority") ? integer(obj.get("priority")) : 0;
        var when = properties(obj,"when");
        var rename = properties(obj,"rename");
        var add = properties(obj,"add");
        var values = new TreeMap<String,Map<String,String>>();
        var drop = new TreeMap<String,Set<String>>();
        if (obj.has("values")) for (var pair : object(obj.get("values")).entrySet()) {
            if (!property(pair.getKey())) throw error("Invalid property " + pair.getKey());
            var table = new TreeMap<String,String>();
            for (var value : object(pair.getValue()).entrySet()) {
                if (!value(value.getKey())) throw error("Invalid input value");
                table.put(value.getKey(),text(value.getValue()));
            }
            if (table.isEmpty()) throw error("Empty values table " + id);
            values.put(pair.getKey(),table);
        }
        if (obj.has("drop")) for (var pair : object(obj.get("drop")).entrySet()) {
            if (!property(pair.getKey())) throw error("Invalid dropped property " + pair.getKey());
            drop.put(pair.getKey(),strings(pair.getValue()));
        }
        var loss = obj.has("loss") ? strings(obj.get("loss")) : Set.<String>of();
        if (retain) fields(obj,"id","from","to","mode","priority","when");
        if (new HashSet<>(rename.values()).size() != rename.size() || !rename.values().stream().allMatch(MigrationRules::property)
                || !Collections.disjoint(rename.keySet(),drop.keySet()) || !Collections.disjoint(add.keySet(),to.properties().keySet()))
            throw error("Conflicting property edits " + id);
        for (var condition : when.entrySet()) {
            String key = condition.getKey(), value = condition.getValue();
            if (from.properties().containsKey(key) && !value.equals(from.properties().get(key))
                || drop.containsKey(key) && !drop.get(key).contains(value)) throw error("Contradictory conditions " + id);
        }
        if (from.meta() >= 0 && (!when.isEmpty() || !drop.isEmpty() || !rename.isEmpty() || !values.isEmpty()))
            throw error("A metadata selector cannot also transform source properties " + id);
        if (to.meta() >= 0 && (!add.isEmpty() || !rename.isEmpty() || !values.isEmpty()))
            throw error("An output with metadata has no properties " + id);
        if (lossy) {
            if (loss.isEmpty()) throw error("Missing loss declaration " + id);
            if (!from.block().equals(to.block()) && !loss.contains("block_identity")) throw error("Undeclared block_identity " + id);
            if (from.meta() >= 0 && from.meta() != to.meta() && !loss.contains("metadata")) throw error("Undeclared metadata " + id);
            for (var key : drop.keySet()) if (!loss.contains("property." + key)) throw error("Undeclared property." + key + " in " + id);
            for (var pair : values.entrySet()) if (!oneToOne(pair.getValue()) && !loss.contains("property." + pair.getKey()))
                throw error("Undeclared many-to-one value map " + id);
            for (var item : loss) if (!item.equals("block_identity") && !item.equals("metadata")
                && !(item.startsWith("property.") && (drop.containsKey(item.substring(9)) || values.containsKey(item.substring(9)))))
                throw error("Unknown loss " + item);
        } else if (!loss.isEmpty() || drop.values().stream().anyMatch(v -> v.size() != 1)
                || !values.values().stream().allMatch(MigrationRuleCompiler::oneToOne))
            throw error("Equivalent rules cannot discard information " + id);
        add(new Rule(id,tier,priority,lossy,allow,false,from,to,when,rename,values,add,drop,loss));
    }
    private void add(Rule r) throws IOException {
        if (rules.size() >= 10000) throw error("Too many expanded migration rules");
        var key = List.<Object>of(r.from().version(),r.to().version(),r.from().block(),r.tier(),r.priority());
        var group = conflicts.computeIfAbsent(key,k -> new ArrayList<>());
        for (var old : group) {
            if (!r.from().overlaps(old.from()) || !Endpoint.compatible(r.to().loader(),old.to().loader())) continue;
            if (old.to().block().equals(r.to().block()) && !Endpoint.compatible(old.to().modVersion(),r.to().modVersion())) continue;
            if (!disjoint(old,r) && !disjoint(r,old)) throw error("Ambiguous rules " + r.id() + " and " + old.id());
        }
        group.add(r);
        rules.add(r);
    }

    private static boolean disjoint(Rule left, Rule right) {
        for (var when : left.when().entrySet()) {
            var key = when.getKey();
            String expected = right.when().getOrDefault(key,right.from().properties().get(key));
            if (expected != null && !expected.equals(when.getValue()) ||
                right.drop().containsKey(key) && !right.drop().get(key).contains(when.getValue())) return true;
        }
        for (var drop : left.drop().entrySet()) {
            var key = drop.getKey();
            var fixed = right.from().properties().get(key);
            if (fixed != null && !drop.getValue().contains(fixed) || right.drop().containsKey(key)
                && Collections.disjoint(drop.getValue(),right.drop().get(key))) return true;
        }
        return false;
    }

    private static boolean oneToOne(Map<String,String> map) { return new HashSet<>(map.values()).size() == map.size(); }
    private static Map<String,String> reverse(Map<String,String> map) {
        var result = new TreeMap<String,String>();
        map.forEach((k,v) -> result.put(v,k));
        return result;
    }
    static boolean inverse(Rule a, Rule b) {
        if (b.lossy() || b.identity() || b.tier() == Tier.RETAIN || !a.from().equals(b.to()) || !a.to().equals(b.from())
            || !reverse(a.rename()).equals(b.rename()) || a.values().size() != b.values().size()
            || a.add().size() != b.drop().size() || b.add().size() != a.drop().size()) return false;
        for (var pair : a.values().entrySet()) {
            String original = b.rename().getOrDefault(pair.getKey(),pair.getKey());
            if (!reverse(pair.getValue()).equals(b.values().get(original))) return false;
        }
        for (var pair : a.add().entrySet()) if (!Set.of(pair.getValue()).equals(b.drop().get(pair.getKey()))) return false;
        for (var pair : b.add().entrySet()) if (!Set.of(pair.getValue()).equals(a.drop().get(pair.getKey()))) return false;
        return true;
    }

    MigrationRules finish(CompatibilityRules builtin) throws IOException {
        var grouped = new HashMap<Endpoint,List<Rule>>();
        for (var r : rules) grouped.computeIfAbsent(r.from(),k -> new ArrayList<>()).add(r);
        for (var r : rules) if (!r.identity() && !r.lossy() && r.tier() != Tier.RETAIN) {
            if (grouped.getOrDefault(r.to(),List.of()).stream().noneMatch(other -> inverse(r,other)))
                throw error("Equivalent rule needs a checked reverse or an identity " + r.id());
        }
        rejectCycles();
        rules.sort(Comparator.comparing(Rule::id).thenComparing(r -> r.from().version()).thenComparing(r -> r.to().version()));
        List<Object> canonical = new ArrayList<>();
        canonical.add("terrain-v2");
        canonical.add(builtin.fingerprint);
        canonical.add(packs);
        for (var rule : rules) canonical.add(List.of(rule.id(),rule.tier().name(),rule.priority(),rule.lossy(),rule.allowed(),
            rule.identity(),fields(rule.from()),fields(rule.to()),rule.when(),rule.rename(),rule.values(),rule.add(),rule.drop(),rule.loss()));
        try {
            var hash = MessageDigest.getInstance("SHA-256").digest(GSON.toJson(canonical).getBytes(StandardCharsets.UTF_8));
            return new MigrationRules(builtin,rules,HexFormat.of().formatHex(hash),packs.keySet());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static List<Object> fields(Endpoint endpoint) {
        return List.of(endpoint.version(),endpoint.loader(),endpoint.modVersion(),endpoint.block(),endpoint.meta(),endpoint.properties());
    }

    // A lossy chain must not silently act as a reversible identity on a later transfer.
    private void rejectCycles() throws IOException {
        var edges = new HashMap<Endpoint,Set<Endpoint>>();
        var degree = new HashMap<Endpoint,Integer>();
        for (var r : rules) if (r.lossy()) {
            degree.putIfAbsent(r.from(),0);
            if (edges.computeIfAbsent(r.from(),k -> new HashSet<>()).add(r.to()))
                degree.merge(r.to(),1,Integer::sum);
        }
        var queue = new ArrayDeque<Endpoint>();
        degree.forEach((k,v) -> { if (v == 0) queue.addLast(k); });
        int seen = 0;
        while (!queue.isEmpty()) {
            seen++;
            for (var target : edges.getOrDefault(queue.removeFirst(),Set.of()))
                if (degree.merge(target,-1,Integer::sum) == 0) queue.addLast(target);
        }
        if (seen != degree.size()) throw error("Cyclic lossy terrain rules");
    }

    private static Endpoint endpoint(JsonObject obj, boolean retainTarget) throws IOException {
        if (retainTarget) fields(obj,"version","loader");
        else fields(obj,"version","loader","modVersion","block","meta","properties");
        String version = string(obj,"version");
        if (!GameVersion.CODECS.contains(version)) throw error("Unknown game version " + version);
        String loader = obj.has("loader") ? string(obj,"loader").toLowerCase(Locale.ROOT) : "";
        if (!loader.isEmpty() && GameVersion.loaders(version).stream().noneMatch(loader::equalsIgnoreCase))
            throw error("Unsupported loader " + loader + " for " + version);
        String mod = obj.has("modVersion") ? string(obj,"modVersion") : "";
        String block = retainTarget ? "" : name(string(obj,"block"));
        boolean numeric = GameVersion.supports(version,GameVersion.Feature.LEGACY_LEVEL_DATA);
        int meta = obj.has("meta") ? integer(obj.get("meta")) : -1;
        var props = properties(obj,"properties");
        if (!retainTarget && (numeric ? meta < 0 || meta > 15 || !props.isEmpty() : obj.has("meta")))
            throw error("Expected named " + (numeric ? "block with metadata 0..15" : "block state without metadata") + " for " + version);
        if (!retainTarget && block.startsWith("epoch_nexus:")) throw error("Internal projection blocks are reserved");
        return new Endpoint(version,loader,mod,block,meta,props);
    }
    private static Map<String,String> properties(JsonObject obj, String name) throws IOException {
        if (!obj.has(name)) return Map.of();
        var result = new TreeMap<String,String>();
        for (var pair : object(obj.get(name)).entrySet()) {
            if (!property(pair.getKey()) || result.size() >= 128) throw error("Invalid property " + pair.getKey());
            result.put(pair.getKey(),text(pair.getValue()));
        }
        return result;
    }
    private static Set<String> strings(JsonElement value) throws IOException {
        var result = new TreeSet<String>();
        for (var item : array(value)) if (!result.add(text(item))) throw error("Duplicate value " + item);
        if (result.isEmpty()) throw error("Expected a non-empty list");
        return Collections.unmodifiableSet(result);
    }
    private String unique(String id) throws IOException {
        if (!ids.add(name(id))) throw error("Duplicate identity or rule " + id);
        return id;
    }
    private static String name(String s) throws IOException {
        if (!validName(s)) throw error("Invalid registry name " + s);
        return s;
    }
    private static String string(JsonObject obj,String key) throws IOException {
        if (!obj.has(key)) throw error("Missing " + key);
        return text(obj.get(key));
    }
    private static String text(JsonElement element) throws IOException {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                || !value(element.getAsString())) throw error("Expected non-empty string");
        return element.getAsString();
    }
    private static int integer(JsonElement element) throws IOException {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
            throw error("Expected integer");
        try { return element.getAsBigDecimal().intValueExact(); }
        catch (ArithmeticException invalid) { throw error("Invalid integer"); }
    }
    private static JsonObject object(JsonElement e) throws IOException {
        if (e == null || !e.isJsonObject()) throw error("Expected object");
        return e.getAsJsonObject();
    }
    private static JsonArray array(JsonElement e) throws IOException {
        if (e == null || !e.isJsonArray()) throw error("Expected array");
        return e.getAsJsonArray();
    }
    private static void fields(JsonObject obj, String... keys) throws IOException {
        var allowed = Arrays.asList(keys);
        for (var e : obj.entrySet()) if (!allowed.contains(e.getKey())) throw error("Unknown field " + e.getKey());
    }
    private static IOException error(String message) { return new IOException(message); }
}
