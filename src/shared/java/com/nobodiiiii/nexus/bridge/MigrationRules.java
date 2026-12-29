package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;

/** Public block state only. The destination is always the final authority for construction. */
public final class MigrationRules {
    public enum Outcome { EXACT, EQUIVALENT, LOSSY, RETAIN }
    enum Tier { RETAIN, OVERRIDE, EQUIVALENT, LOSSY }

    /** Metadata is local to a named pre-flattening block. A numeric registry ID is never an endpoint. */
    public record State(String block, Map<String,String> properties, int meta) {
        public State {
            if (!validName(block) || meta < -1 || meta > 15 || meta >= 0 && !properties.isEmpty() || properties.size() > 128)
                throw new IllegalArgumentException("Invalid terrain state " + block);
            for (var e : properties.entrySet()) if (!property(e.getKey()) || !value(e.getValue()))
                throw new IllegalArgumentException("Invalid public property " + e.getKey());
            properties = Collections.unmodifiableMap(new TreeMap<>(properties));
        }
        public State(String block, Map<String,String> properties) { this(block,properties,-1); }
        public boolean vanilla() { return block.startsWith("minecraft:"); }
    }
    public record Environment(String version, String loader, Map<String,String> mods, String registry) {
        public Environment(String version,String loader,Map<String,String> mods) {
            this(version,loader,mods,MappingCatalog.fingerprint(version,loader,mods,List.of()));
        }
        public Environment {
            GameVersion.require(version);
            loader = loader.toLowerCase(Locale.ROOT);
            if (GameVersion.loaders(version).stream().noneMatch(loader::equalsIgnoreCase)
                    || !registry.matches("[0-9a-f]{64}") || mods.size() > 10000) throw new IllegalArgumentException("Invalid native environment");
            mods = Collections.unmodifiableMap(new TreeMap<>(mods));
        }
    }

    /** Returning null rejects just this output. Malformed input and I/O failures abort the transaction. */
    public interface Registry<T> extends CompatibilityRules.SchemaLookup {
        T construct(State state) throws IOException;
        @Override default Map<String,Set<String>> schema(String block) { return null; }
    }
    public record Decision<T>(Outcome outcome, String rule, State output, T nativeState, Set<String> losses, String reason) {
        public boolean retained() { return outcome == Outcome.RETAIN; }
    }
    record Endpoint(String version, String loader, String modVersion, String block, int meta, Map<String,String> properties) {
        boolean accepts(Environment env) {
            if (!env.version.equals(version) || !loader.isEmpty() && !loader.equals(env.loader)) return false;
            if (modVersion.isEmpty()) return true;
            String mod = block.substring(0,block.indexOf(':'));
            return modVersion.equals(env.mods.get(mod));
        }
        boolean matches(State state) {
            return block.equals(state.block) && meta == state.meta && state.properties.entrySet().containsAll(properties.entrySet());
        }
        boolean overlaps(Endpoint b) {
            if (!version.equals(b.version) || !block.equals(b.block) || meta != b.meta
                || !compatible(loader,b.loader) || !compatible(modVersion,b.modVersion)) return false;
            for (var p : properties.entrySet()) if (b.properties.containsKey(p.getKey())
                && !p.getValue().equals(b.properties.get(p.getKey()))) return false;
            return true;
        }
        static boolean compatible(String a,String b) { return a.isEmpty() || b.isEmpty() || a.equals(b); }
    }

    record Rule(String id, Tier tier, int priority, boolean lossy, boolean allowed, boolean identity,
                Endpoint from, Endpoint to, Map<String,String> when, Map<String,String> rename,
                Map<String,Map<String,String>> values, Map<String,String> add,
                Map<String,Set<String>> drop, Set<String> loss) {
        boolean matches(State s, Environment source, Environment target) {
            if (!from.matches(s) || !from.accepts(source) || !to.accepts(target)) return false;
            if (!s.properties.entrySet().containsAll(when.entrySet())) return false;
            for (var entry : drop.entrySet()) {
                String v = s.properties.get(entry.getKey());
                if (v == null || !entry.getValue().contains(v)) return false;
            }
            return true;
        }

        State apply(State input) {
            var props = new TreeMap<>(input.properties);
            if (identity) for (String k : from.properties.keySet()) props.remove(k);
            for (var key : drop.keySet()) props.remove(key);
            var renamed = new TreeMap<String,String>();
            for (var pair : rename.entrySet()) {
                String value = props.remove(pair.getKey());
                if (value == null || renamed.put(pair.getValue(),value) != null) return null;
            }
            for (var pair : renamed.entrySet()) if (props.put(pair.getKey(),pair.getValue()) != null) return null;
            for (var pair : values.entrySet()) {
                var before = props.get(pair.getKey());
                String mapped = before == null ? null : pair.getValue().get(before);
                if (mapped == null) return null;
                props.put(pair.getKey(),mapped);
            }
            for (var pair : add.entrySet()) if (props.put(pair.getKey(),pair.getValue()) != null) return null;
            for (var pair : to.properties.entrySet()) if (props.put(pair.getKey(),pair.getValue()) != null) return null;
            if (to.meta >= 0 && !props.isEmpty()) return null;
            return new State(to.block,props,to.meta);
        }
    }

    private record Lookup(String from,String to,String block) {}
    private record Input(State original,State canonical) {}
    private final Map<Lookup,List<Rule>> rules;
    private final CompatibilityRules builtins;
    private final String fingerprint;
    private final Set<String> packs;

    MigrationRules(CompatibilityRules builtins, Collection<Rule> compiled, String fingerprint, Set<String> packs) {
        this.builtins = builtins;
        this.fingerprint = fingerprint;
        this.packs = Collections.unmodifiableSet(new TreeSet<>(packs));
        var entries = new HashMap<Lookup,List<Rule>>();
        for (Rule r : compiled) entries.computeIfAbsent(new Lookup(r.from.version,r.to.version,r.from.block),
            key -> new ArrayList<>()).add(r);
        var order = Comparator.comparing(Rule::tier).thenComparing(Comparator.comparingInt(Rule::priority).reversed())
            .thenComparing(Rule::id);
        entries.values().forEach(group -> group.sort(order));
        rules = entries;
    }

    public String fingerprint() { return fingerprint; }
    public Set<String> packs() { return packs; }
    public boolean declared(String from,String to,String block) {
        return rules.containsKey(new Lookup(from,to,block));
    }
    public <T> Resolver<T> bind(Environment from, Environment to, Registry<T> registry) {
        return new Resolver<>(from,to,registry);
    }

    /** Cache one decision per distinct public state for this sealed pair of registries. */
    public final class Resolver<T> {
        private final Environment from,to;
        private final Registry<T> registry;
        private final Map<Input,Decision<T>> cache = new HashMap<>();

        private Resolver(Environment from, Environment to, Registry<T> registry) {
            if (from.version.equals(to.version)) throw new IllegalArgumentException("One native world per version");
            this.from = from;
            this.to = to;
            this.registry = registry;
        }

        public Decision<T> resolve(State input) throws IOException { return resolve(input,input); }

        /** Old vanilla metadata also has a verified, context-resolved spelling for the modern registry. */
        public Decision<T> resolve(State original, State canonical) throws IOException {
            if (original != canonical && !original.equals(canonical) &&
                    (original.meta < 0 || !original.vanilla() || !canonical.vanilla() || canonical.meta >= 0))
                throw new IOException("Invalid canonical state for " + original.block);
            var key = new Input(original,canonical);
            var found = cache.get(key);
            if (found != null) return found;
            var result = decide(original,canonical);
            if (cache.size() < 65536) cache.put(key,result);
            return result;
        }

        private Decision<T> decide(State original, State canonical) throws IOException {
            var candidates = rules.getOrDefault(new Lookup(from.version,to.version,original.block),List.of());
            for (var tier : Tier.values()) {
                if (tier == Tier.EQUIVALENT && canonical.vanilla() && canonical.meta < 0) {
                    T exact = registry.construct(canonical);
                    if (exact != null) return new Decision<>(Outcome.EXACT,"",canonical,exact,Set.of(),"");
                }
                if (tier == Tier.LOSSY && canonical.vanilla() && canonical.meta < 0) {
                    var equivalent = builtins.resolveAfterNativeMiss(
                        new CanonicalBlockState(canonical.block,canonical.properties,false,""),to.version,to.mods,registry);
                    if (equivalent.compatible() && !equivalent.rules.isEmpty()) {
                        var state = new State(equivalent.block,equivalent.properties);
                        T nativeValue = registry.construct(state);
                        if (nativeValue != null) return new Decision<>(Outcome.EQUIVALENT,equivalent.rules.get(0),
                            state,nativeValue,Set.of(),"");
                    }
                }
                Rule match = null;
                for (Rule rule : candidates) if (rule.tier == tier && rule.matches(original,from,to)) {
                    if (match != null && match.priority == rule.priority) throw new IOException("Ambiguous rules " + match.id + " / " + rule.id);
                    if (match != null) break;
                    match = rule;
                }
                if (match == null) continue;
                if (tier == Tier.RETAIN) return retain(match.id,"explicit_retain");
                if (match.lossy && !match.allowed) return retain(match.id,"lossy_disabled");
                var state = match.apply(original);
                if (state == null) return retain(match.id,"unmapped_property");
                if (!match.lossy && !roundTrip(match,original,state)) return retain(match.id,"non_reversible");
                T resolved = registry.construct(state);
                if (resolved == null) return retain(match.id,"unavailable_target");
                return new Decision<>(match.lossy ? Outcome.LOSSY : Outcome.EQUIVALENT,match.id,state,resolved,match.loss,"");
            }
            return retain("",original.vanilla() ? "unsupported_state" : "undeclared_mod_state");
        }
        private boolean roundTrip(Rule forward, State original, State output) {
            for (var reverse : rules.getOrDefault(new Lookup(to.version,from.version,output.block),List.of())) {
                if (!reverse.matches(output,to,from)) continue;
                if (reverse.tier == Tier.RETAIN || reverse.lossy) return false;
                if (forward.identity ? !reverse.identity || !forward.id.equals(reverse.id)
                        : !MigrationRuleCompiler.inverse(forward,reverse)) return false;
                return original.equals(reverse.apply(output));
            }
            return false;
        }
        private Decision<T> retain(String rule, String reason) {
            return new Decision<>(Outcome.RETAIN,rule,null,null,Set.of(),reason);
        }
    }
    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-zA-Z0-9_.-]+:[a-zA-Z0-9_./-]+");
    private static final java.util.regex.Pattern KEY = java.util.regex.Pattern.compile("[a-zA-Z0-9_.-]+");
    static boolean validName(String s) { return s != null && s.length() <= 256 && NAME.matcher(s).matches(); }
    static boolean property(String s) { return s != null && s.length() <= 128 && KEY.matcher(s).matches(); }
    static boolean value(String s) { return s != null && !s.isEmpty() && s.length() <= 256 && s.chars().noneMatch(Character::isISOControl); }
}
