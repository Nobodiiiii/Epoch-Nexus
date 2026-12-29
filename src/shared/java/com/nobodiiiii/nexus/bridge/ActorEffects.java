package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Projects live mob effects and retains unsupported fields while the live effect still matches. */
public final class ActorEffects {
    public static final String CARRY = "@effects";
    private static final String EFFECTS = "ActiveEffects";
    private static final String ID = "Id", HIDDEN = "HiddenEffect", FACTOR = "FactorCalculationData";
    private static final String PARTICLES = "ShowParticles", ICON = "ShowIcon", CURATIVE = "CurativeItems";
    private static final String WITNESS = "ExpectedEffect", EXTENSION = "SourceFields";
    private static final Set<String> ARCHIVED_FIELDS = new HashSet<>(Arrays.asList(HIDDEN, FACTOR, PARTICLES, ICON));

    private ActorEffects() {}

    public static void project(SnbtFields data, SnbtFields carry, String source, String target) throws IOException {
        if (source.equals(target)) return;
        SnbtFields previous = carry.compound(CARRY), pending = new SnbtFields();
        Map<String, String> effects = byIdentity(data);
        if (effects.isEmpty()) {
            data.remove(EFFECTS);
            carry.remove(CARRY);
            return;
        }
        boolean oldest = "1.7.10".equals(target), legacy = oldest || "1.12.2".equals(target);
        boolean newest = GameVersion.supports(target, GameVersion.Feature.INTEGER_EFFECT_IDS);
        List<String> output = new ArrayList<>(effects.size());
        for (Map.Entry<String, String> entry : effects.entrySet()) {
            String id = entry.getKey();
            SnbtFields effect = PotionMetadata.projectEffect(entry.getValue(), null);
            removeDefaultCure(effect);
            restore(effect, previous.compound(id));
            SnbtFields retained = new SnbtFields();
            if (!newest) move(effect, retained, FACTOR);
            if (legacy || !newest && hasNestedFactor(effect)) move(effect, retained, HIDDEN);
            if (legacy) move(effect, retained, ICON);
            if (oldest && effect.has(PARTICLES)) {
                if (effect.integer(PARTICLES, 1) == 0) move(effect, retained, PARTICLES);
                else effect.remove(PARTICLES);
            }
            // A missing registry type or unrepresentable duration has no live witness for a later clear.
            // Fail the projection and leave the source actor as the authoritative record.
            output.add(PotionMetadata.projectEffect(effect.toString(), target).toString());
            if (!retained.empty()) {
                SnbtFields guarded = new SnbtFields();
                guarded.put(WITNESS, witness(effect));
                guarded.raw(EXTENSION, retained.toString());
                pending.raw(id, guarded.toString());
            }
        }
        data.raw(EFFECTS, list(output));
        carry.raw(CARRY, pending.empty() ? null : pending.toString());
    }

    private static void restore(SnbtFields effect, SnbtFields previous) throws IOException {
        if (!previous.has(WITNESS) || !previous.get(WITNESS).equals(witness(effect))) return;
        SnbtFields fields = previous.compound(EXTENSION);
        if (!ARCHIVED_FIELDS.containsAll(fields.keys())) throw new IOException("Invalid archived status effect fields");
        for (String key : fields.keys()) if (!effect.has(key)) effect.raw(key, fields.raw(key));
    }

    private static void move(SnbtFields from, SnbtFields to, String key) {
        if (!from.has(key)) return;
        to.raw(key, from.raw(key));
        from.remove(key);
    }

    private static boolean hasNestedFactor(SnbtFields effect) throws IOException {
        if (!effect.has(HIDDEN)) return false;
        SnbtFields nested = effect.compound(HIDDEN);
        return nested.has(FACTOR) || hasNestedFactor(nested);
    }

    private static void removeDefaultCure(SnbtFields effect) throws IOException {
        if (effect.has(CURATIVE)) {
            List<String> cures = SnbtFields.list(effect.raw(CURATIVE));
            if (cures.size() != 1) throw new IOException("Custom curative items require their source status effect");
            SnbtFields cure = SnbtFields.parse(cures.get(0));
            if (!Arrays.asList("id", "Count", "Damage").containsAll(cure.keys()) || !"minecraft:milk_bucket".equals(cure.get("id"))
                    || cure.integer("Count", 0) != 1 || cure.integer("Damage", 0) != 0)
                throw new IOException("Custom curative items require their source status effect");
            effect.remove(CURATIVE);
        }
        if (effect.has(HIDDEN)) {
            SnbtFields nested = effect.compound(HIDDEN);
            removeDefaultCure(nested);
            effect.raw(HIDDEN, nested.toString());
        }
    }

    /** Native serializers order the collection independently of the incoming list. */
    public static void alignExpected(SnbtFields expected, SnbtFields observed, String target) throws IOException {
        if (!expected.has(EFFECTS)) return;
        Map<String, String> wanted = byIdentity(expected), actual = byIdentity(observed);
        if (!wanted.keySet().equals(actual.keySet())) throw new IOException("Entity active effect identities changed during load in " + target);
        if (!observed.has(EFFECTS)) expected.remove(EFFECTS);
        else {
            List<String> ordered = new ArrayList<>(actual.size());
            for (String id : actual.keySet()) ordered.add(wanted.get(id));
            expected.raw(EFFECTS, list(ordered));
        }
    }

    private static Map<String, String> byIdentity(SnbtFields data) throws IOException {
        Map<String, String> ids = new LinkedHashMap<>();
        if (!data.has(EFFECTS)) return ids;
        for (String raw : SnbtFields.list(data.raw(EFFECTS))) {
            String id = PotionMetadata.projectEffect(raw, null).get(ID);
            if (id.isEmpty() || ids.put(id, raw) != null) throw new IOException("Invalid or duplicate active effect identity " + id);
        }
        return ids;
    }

    private static String witness(SnbtFields effect) throws IOException {
        SnbtFields normalized = effect.copy();
        normalizeDefaults(normalized);
        return ordered(normalized).toString();
    }

    private static void normalizeDefaults(SnbtFields effect) throws IOException {
        effect.number("Duration", effect.integer("Duration", 0));
        effect.raw("Amplifier", effect.integer("Amplifier", 0) + "b");
        effect.raw("Ambient", bool(effect, "Ambient", 0));
        effect.raw(PARTICLES, bool(effect, PARTICLES, 1));
        effect.raw(ICON, bool(effect, ICON, effect.integer(PARTICLES, 1)));
        if (effect.has(HIDDEN)) {
            SnbtFields nested = effect.compound(HIDDEN);
            normalizeDefaults(nested);
            effect.raw(HIDDEN, nested.toString());
        }
    }

    private static String bool(SnbtFields effect, String key, int fallback) throws IOException {
        return effect.integer(key, fallback) == 0 ? "0b" : "1b";
    }

    private static SnbtFields ordered(SnbtFields input) throws IOException {
        SnbtFields output = new SnbtFields();
        for (String key : new TreeSet<>(input.keys())) {
            String raw = input.raw(key);
            output.raw(key, raw.startsWith("{") ? ordered(input.compound(key)).toString() : raw);
        }
        return output;
    }

    private static String list(List<String> entries) { return "[" + String.join(",", entries) + "]"; }
}
