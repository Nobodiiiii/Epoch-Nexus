package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.function.Predicate;

/** Scoreboard SavedData projection, scoped to the last native view of each editable row. */
public final class ScoreboardWorldData {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5", TRAILS = "1.20.1";
    private static final String OBJECTIVES = "Objectives", TEAMS = "Teams", SCORES = "PlayerScores", SLOTS = "DisplaySlots";
    private static final String DISPLAY = "DisplayName", CRITERION = "CriteriaName", RENDER = "RenderType";
    private static final String PREFIX = "MemberNamePrefix", SUFFIX = "MemberNameSuffix";
    private static final String CUSTOM = "minecraft.custom:minecraft.";
    private static final String[] MODERN_TEAM = {"TeamColor", "NameTagVisibility", "DeathMessageVisibility", "CollisionRule"};
    private static final Set<String> COLORS = new HashSet<>(Arrays.asList("black", "dark_blue", "dark_green", "dark_aqua",
            "dark_red", "dark_purple", "gold", "gray", "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow", "white"));
    private static final Map<String, String> TO_MODERN = new HashMap<>(), TO_LEGACY = new HashMap<>();

    static {
        for (String name : Arrays.asList("leaveGame", "timeSinceDeath", "sneakTime", "walkOneCm", "crouchOneCm",
                "sprintOneCm", "swimOneCm", "fallOneCm", "climbOneCm", "flyOneCm", "diveOneCm", "minecartOneCm",
                "boatOneCm", "pigOneCm", "horseOneCm", "aviateOneCm", "jump", "drop", "damageDealt", "damageTaken",
                "deaths", "mobKills", "animalsBred", "playerKills", "fishCaught", "talkedToVillager", "tradedWithVillager", "sleepInBed"))
            criterionAlias(name, name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT));
        criterionAlias("playOneMinute", "play_time");
        criterionAlias("cakeSlicesEaten", "eat_cake_slice");
        criterionAlias("cauldronFilled", "fill_cauldron");
        criterionAlias("cauldronUsed", "use_cauldron");
        criterionAlias("armorCleaned", "clean_armor");
        criterionAlias("bannerCleaned", "clean_banner");
        criterionAlias("brewingstandInteraction", "interact_with_brewingstand");
        criterionAlias("beaconInteraction", "interact_with_beacon");
        criterionAlias("dropperInspected", "inspect_dropper");
        criterionAlias("hopperInspected", "inspect_hopper");
        criterionAlias("dispenserInspected", "inspect_dispenser");
        criterionAlias("noteblockPlayed", "play_noteblock");
        criterionAlias("noteblockTuned", "tune_noteblock");
        criterionAlias("flowerPotted", "pot_flower");
        criterionAlias("trappedChestTriggered", "trigger_trapped_chest");
        criterionAlias("enderchestOpened", "open_enderchest");
        criterionAlias("itemEnchanted", "enchant_item");
        criterionAlias("recordPlayed", "play_record");
        criterionAlias("furnaceInteraction", "interact_with_furnace");
        criterionAlias("craftingTableInteraction", "interact_with_crafting_table");
        criterionAlias("chestOpened", "open_chest");
        criterionAlias("shulkerBoxOpened", "open_shulker_box");
    }

    private ScoreboardWorldData() {}

    public static final class Projection {
        public final String body, witness;

        private Projection(String body, String witness) {
            this.body = body;
            this.witness = witness;
        }
    }

    public static Projection project(String canonicalBody, String target, Predicate<String> targetCriterion) throws IOException {
        Board board = Board.read(canonicalBody);
        board.validateRelations();
        Board residual = new Board();
        SnbtFields witness = new SnbtFields();
        witness.put("version", target);
        if (!fitsIdentities(board, target)) {
            witness.raw("opaque", canonicalBody);
            return new Projection(new Board().encode(), witness.toString());
        }
        boolean numeric = NUMERIC.equals(target), plain = legacy(target);
        boolean formats = GameVersion.supports(target, GameVersion.Feature.SCORE_FORMATS);
        for (Map.Entry<String, SnbtFields> objective : board.objectives.entrySet()) {
            SnbtFields live = objective.getValue(), saved = identity(live, false);
            String criterion = string(live, CRITERION);
            String supported = projectCriterion(criterion, target, targetCriterion);
            if (!criterion.equals(supported)) {
                if (!criterion.equals(canonicalCriterion(supported)))
                    remember(saved, live, CRITERION, CRITERION, SnbtFields.quote(supported));
                live.put(CRITERION, supported);
            }
            caption(live, saved, DISPLAY, target, 32, objective.getKey());
            if (numeric) hide(live, saved, RENDER);
            else if (!live.has(RENDER)) live.put(RENDER, "integer");
            if (!formats) {
                hide(live, saved, "format");
                hide(live, saved, "display_auto_update");
            }
            if (saved.has(CRITERION) || saved.has(RENDER) || saved.has("format") || saved.has("display_auto_update"))
                rememberObjective(live, saved);
            if (saved.keys().size() > 1) residual.objectives.put(objective.getKey(), saved);
        }
        for (Map.Entry<String, SnbtFields> team : board.teams.entrySet()) {
            SnbtFields live = team.getValue(), saved = identity(live, false);
            caption(live, saved, DISPLAY, target, 32, team.getKey());
            caption(live, saved, PREFIX, target, 16, "");
            caption(live, saved, SUFFIX, target, 16, "");
            if (numeric) for (String field : MODERN_TEAM) hide(live, saved, field);
            if (plain) {
                live.raw("Prefix", live.raw(PREFIX));
                live.raw("Suffix", live.raw(SUFFIX));
                live.remove(PREFIX);
                live.remove(SUFFIX);
            }
            if (saved.keys().size() > 1) residual.teams.put(team.getKey(), saved);
        }
        if (!formats) {
            for (Map.Entry<String, SnbtFields> score : board.scores.entrySet()) {
                SnbtFields live = score.getValue();
                if (!(numeric && live.has("Locked")) && !live.has("format") && !live.has("display")) continue;
                SnbtFields saved = identity(live, true);
                if (numeric) hide(live, saved, "Locked");
                hide(live, saved, "format");
                hide(live, saved, "display");
                if (saved.has("format") || saved.has("display")) {
                    String name = live.get("Objective");
                    SnbtFields objective = board.objectives.get(name);
                    rememberObjective(objective, residual.objectives.computeIfAbsent(name, key -> identity(objective, false)));
                }
                saved.raw("points", live.raw("Score"));
                residual.scores.put(score.getKey(), saved);
            }
        }
        if (numeric) {
            for (String slot : new ArrayList<>(board.slots.keys())) if (slotIndex(slot) > 2) {
                String objective = board.slots.get(slot);
                SnbtFields live = board.objectives.get(objective);
                rememberObjective(live, residual.objectives.computeIfAbsent(objective, name -> identity(live, false)));
                residual.slots.raw(slot, board.slots.raw(slot));
                board.slots.remove(slot);
            }
        }
        if (!residual.empty()) witness.raw("rows", residual.encode());
        return new Projection(board.encode(), residual.empty() ? null : witness.toString());
    }

    /** Collect the latest native board in the shared schema, ignoring stale witnesses for changed or removed rows. */
    public static String capture(String nativeBody, String version, String witness) throws IOException {
        Board nativeBoard = Board.read(nativeBody);
        SnbtFields evidence = witness == null ? new SnbtFields() : SnbtFields.parse(witness);
        if (!version.equals(evidence.get("version"))) evidence = new SnbtFields();
        if (evidence.has("opaque") && nativeBoard.empty()) return evidence.raw("opaque");
        Board residual = evidence.has("rows") ? Board.read(evidence.raw("rows")) : new Board();
        boolean plain = legacy(version);
        Set<String> witnessedObjectives = new HashSet<>();
        for (Map.Entry<String, SnbtFields> objective : nativeBoard.objectives.entrySet()) {
            SnbtFields live = objective.getValue(), before = live.copy(), saved = residual.objectives.get(objective.getKey());
            live.put(CRITERION, canonicalCriterion(string(live, CRITERION)));
            canonicalCaption(live, DISPLAY, DISPLAY, plain);
            restore(live, before, saved, DISPLAY, plain);
            if (saved != null && same(before, DISPLAY, saved, "caption", !plain)
                    && same(before, CRITERION, saved, "criterion", false) && same(before, RENDER, saved, "render", false)) {
                witnessedObjectives.add(objective.getKey());
                restore(live, before, saved, CRITERION, plain);
                restore(live, before, saved, RENDER, plain);
                restore(live, before, saved, "format", plain);
                restore(live, before, saved, "display_auto_update", plain);
            }
        }
        for (Map.Entry<String, SnbtFields> team : nativeBoard.teams.entrySet()) {
            SnbtFields live = team.getValue(), before = live.copy(), saved = residual.teams.get(team.getKey());
            canonicalCaption(live, DISPLAY, DISPLAY, plain);
            canonicalCaption(live, PREFIX, plain ? "Prefix" : PREFIX, plain);
            canonicalCaption(live, SUFFIX, plain ? "Suffix" : SUFFIX, plain);
            for (String field : Arrays.asList(DISPLAY, PREFIX, SUFFIX)) restore(live, before, saved, field, plain);
            for (String field : MODERN_TEAM) restore(live, before, saved, field, plain);
        }
        for (Map.Entry<String, SnbtFields> score : nativeBoard.scores.entrySet()) {
            SnbtFields live = score.getValue(), saved = residual.scores.get(score.getKey());
            if (saved != null && same(live, "Score", saved, "points", false)) {
                restore(live, live, saved, "Locked", plain);
                if (witnessedObjectives.contains(live.get("Objective"))) {
                    restore(live, live, saved, "format", plain);
                    restore(live, live, saved, "display", plain);
                }
            }
        }
        for (String slot : residual.slots.keys()) if (!nativeBoard.slots.has(slot)
                && witnessedObjectives.contains(residual.slots.get(slot)))
            nativeBoard.slots.raw(slot, residual.slots.raw(slot));
        nativeBoard.validateRelations();
        return nativeBoard.encode();
    }

    private static boolean legacy(String version) { return NUMERIC.equals(version) || NAMED.equals(version); }

    private static void criterionAlias(String legacy, String modern) {
        TO_MODERN.put("stat." + legacy, CUSTOM + modern);
        TO_LEGACY.put(CUSTOM + modern, "stat." + legacy);
    }

    private static String canonicalCriterion(String criterion) {
        if ((CUSTOM + "play_one_minute").equals(criterion)) return CUSTOM + "play_time";
        return TO_MODERN.getOrDefault(criterion, criterion);
    }

    private static String projectCriterion(String criterion, String target, Predicate<String> supports) throws IOException {
        if (supports.test(criterion)) return criterion;
        String alias = legacy(target) ? TO_LEGACY.get(criterion)
                : NETHER.equals(target) && (CUSTOM + "play_time").equals(criterion) ? CUSTOM + "play_one_minute" : null;
        if (alias != null && supports.test(alias)) return alias;
        if (!supports.test("dummy")) throw new IOException("Native scoreboard has no dummy criterion");
        return "dummy";
    }

    private static boolean fitsIdentities(Board board, String target) throws IOException {
        if (!legacy(target) && !NETHER.equals(target)) return true;
        for (String name : board.objectives.keySet()) if (name.length() > 16) return false;
        for (Map.Entry<String, SnbtFields> team : board.teams.entrySet()) {
            if (team.getKey().length() > 16) return false;
            if (team.getValue().has("Players")) for (String player : SnbtFields.list(team.getValue().raw("Players")))
                if (stringValue(player).length() > 40) return false;
        }
        for (SnbtFields score : board.scores.values()) if (string(score, "Name").length() > 40) return false;
        return true;
    }

    private static void caption(SnbtFields live, SnbtFields saved, String field, String target, int limit, String fallback)
            throws IOException {
        if (!live.has(field)) return;
        String component = string(live, field);
        JsonElement authored = component(component);
        boolean plain = legacy(target);
        if (!plain && (TRAILS.equals(target) || GameVersion.find(target) == GameVersion.TRIALS || !extendedCaption(authored))) return;
        String simple = ItemMetadata.plain(component);
        String literal = simple == null ? visible(authored) : simple;
        if (literal.isEmpty() && simple == null) literal = fallback;
        String view = plain ? limit(literal, limit) : literalComponent(literal);
        if (!plain || !view.equals(simple)) {
            String nativeField = !plain ? field : PREFIX.equals(field) ? "Prefix" : SUFFIX.equals(field) ? "Suffix" : field;
            remember(saved, live, field, nativeField, SnbtFields.quote(view));
        }
        live.put(field, view);
    }

    private static void canonicalCaption(SnbtFields data, String key, String nativeKey, boolean plain) throws IOException {
        if (!data.has(nativeKey)) return;
        String nativeName = string(data, nativeKey);
        if (!plain) component(nativeName);
        data.remove(nativeKey);
        data.put(key, plain ? literalComponent(nativeName) : nativeName);
    }

    private static String literalComponent(String literal) {
        JsonObject text = new JsonObject();
        text.addProperty("text", literal);
        return text.toString();
    }

    private static JsonElement component(String json) throws IOException {
        if (json.length()>16*1024*1024) throw new IOException("Scoreboard text too large");
        // Older Gson requires a container around top-level strings. Inspect
        // the JSON tokens before its recursive parser, including JSON escapes.
        try (JsonReader reader = new JsonReader(new StringReader("[" + json + "]"))) {
            reader.beginArray();
            checkDepth(reader,0);
            reader.endArray();
            if (reader.peek()!=JsonToken.END_DOCUMENT) throw new IOException("Trailing scoreboard text");
            JsonElement value = new JsonParser().parse(json);
            if (value == null || value.isJsonNull()) throw new IOException("Missing scoreboard text component");
            return value;
        } catch (RuntimeException malformed) {
            throw new IOException("Invalid scoreboard text component", malformed);
        }
    }

    private static void checkDepth(JsonReader reader,int depth) throws IOException {
        if (depth>128) throw new IOException("Scoreboard text nesting too deep");
        switch (reader.peek()) {
            case BEGIN_ARRAY:
                reader.beginArray();
                while (reader.hasNext()) checkDepth(reader,depth+1);
                reader.endArray();
                break;
            case BEGIN_OBJECT:
                reader.beginObject();
                while (reader.hasNext()) {
                    reader.nextName();
                    checkDepth(reader,depth+1);
                }
                reader.endObject();
                break;
            case STRING: case NUMBER: case BOOLEAN: case NULL:
                reader.skipValue();
                break;
            default: throw new IOException("Missing scoreboard text value");
        }
    }

    private static boolean extendedCaption(JsonElement component) {
        if (component.isJsonArray()) {
            for (JsonElement child : component.getAsJsonArray()) if (extendedCaption(child)) return true;
        } else if (component.isJsonObject()) {
            if (component.getAsJsonObject().has("fallback")) return true;
            for (Map.Entry<String, JsonElement> property : component.getAsJsonObject().entrySet())
                if (extendedCaption(property.getValue())) return true;
        }
        return false;
    }

    private static String visible(JsonElement component) {
        if (component.isJsonPrimitive()) return component.getAsString();
        StringBuilder out = new StringBuilder();
        if (component.isJsonArray()) for (JsonElement child : component.getAsJsonArray()) out.append(visible(child));
        else if (component.isJsonObject()) {
            JsonObject text = component.getAsJsonObject();
            for (String key : Arrays.asList("text", "fallback", "translate", "keybind", "selector"))
                if (text.has(key) && text.get(key).isJsonPrimitive()) {
                    out.append(text.get(key).getAsString());
                    break;
                }
            if (text.has("extra")) out.append(visible(text.get("extra")));
        }
        return out.toString();
    }

    private static String limit(String text, int width) {
        if (text.length() <= width) return text;
        if (Character.isHighSurrogate(text.charAt(width - 1))) width--;
        return text.substring(0, width);
    }

    private static void hide(SnbtFields live, SnbtFields saved, String field) {
        if (!live.has(field)) return;
        remember(saved, live, field, field, null);
        live.remove(field);
    }

    private static void remember(SnbtFields witness, SnbtFields desired, String canonical, String nativeKey, String fallback) {
        SnbtFields change = new SnbtFields();
        change.put("field", nativeKey);
        change.raw("original", desired.raw(canonical));
        change.raw("applied", fallback);
        witness.raw(canonical, change.toString());
    }

    private static void rememberObjective(SnbtFields live, SnbtFields saved) {
        saved.raw("caption", live.raw(DISPLAY));
        saved.raw("criterion", live.raw(CRITERION));
        saved.raw("render", live.raw(RENDER));
    }

    private static void restore(SnbtFields live, SnbtFields readback, SnbtFields witness, String field, boolean plain)
            throws IOException {
        if (witness == null || !witness.has(field)) return;
        SnbtFields saved = witness.compound(field);
        String nativeKey = string(saved, "field");
        boolean component = !plain && (DISPLAY.equals(field) || PREFIX.equals(field) || SUFFIX.equals(field));
        if (same(readback, nativeKey, saved, "applied", component)) live.raw(field, saved.raw("original"));
    }

    private static boolean same(SnbtFields observed, String field, SnbtFields witness, String key, boolean json) throws IOException {
        if (observed.has(field) != witness.has(key)) return false;
        if (!observed.has(field)) return true;
        String left = observed.get(field), right = witness.get(key);
        if (left.equals(right)) return true;
        if (!json) return false;
        String literal = ItemMetadata.plain(left);
        return literal != null && literal.equals(ItemMetadata.plain(right)) || component(left).equals(component(right));
    }

    private static SnbtFields identity(SnbtFields row, boolean score) {
        SnbtFields identity = new SnbtFields();
        identity.raw("Name", row.raw("Name"));
        if (score) identity.raw("Objective", row.raw("Objective"));
        return identity;
    }

    private static String string(SnbtFields row, String key) throws IOException {
        return stringValue(row.raw(key));
    }

    private static String stringValue(String raw) throws IOException {
        if (raw == null || !raw.startsWith("\"") && !raw.startsWith("'")) throw new IOException("Invalid scoreboard string");
        return SnbtFields.parse("{value:" + raw + "}").get("value");
    }

    private static int slotIndex(String slot) throws IOException {
        if (!slot.matches("slot_(?:[0-9]|1[0-8])")) throw new IOException("Invalid scoreboard display slot " + slot);
        return Integer.parseInt(slot.substring(5));
    }

    private static final class Board {
        final Map<String, SnbtFields> objectives = new TreeMap<>(), scores = new TreeMap<>(), teams = new TreeMap<>();
        SnbtFields slots = new SnbtFields();

        static Board read(String body) throws IOException {
            Board board = new Board();
            SnbtFields input = SnbtFields.parse(body);
            readRows(input, OBJECTIVES, board.objectives);
            readRows(input, SCORES, board.scores);
            readRows(input, TEAMS, board.teams);
            board.slots = input.compound(SLOTS);
            return board;
        }

        private static void readRows(SnbtFields input, String list, Map<String, SnbtFields> rows) throws IOException {
            if (!input.has(list)) return;
            for (String raw : SnbtFields.list(input.raw(list))) {
                SnbtFields row = SnbtFields.parse(raw);
                String key = string(row, "Name");
                if (key.isEmpty()) throw new IOException("Empty scoreboard identity");
                if (SCORES.equals(list)) key = SnbtFields.quote(key) + SnbtFields.quote(string(row, "Objective"));
                if (rows.put(key, row) != null) throw new IOException("Duplicate scoreboard identity " + key);
            }
        }

        void validateRelations() throws IOException {
            Set<String> members = new HashSet<>();
            for (SnbtFields row : teams.values()) {
                if (row.has("TeamColor") && !COLORS.contains(string(row, "TeamColor"))) throw new IOException("Invalid team color");
                if (row.has("Players")) for (String player : SnbtFields.list(row.raw("Players")))
                    if (!members.add(stringValue(player))) throw new IOException("Duplicate scoreboard team membership");
            }
            for (SnbtFields row : scores.values()) if (!objectives.containsKey(string(row, "Objective")))
                throw new IOException("Score refers to a missing objective");
            for (String key : slots.keys()) {
                slotIndex(key);
                if (!objectives.containsKey(string(slots, key))) throw new IOException("Display slot refers to a missing objective");
            }
        }

        boolean empty() { return objectives.isEmpty() && scores.isEmpty() && teams.isEmpty() && slots.empty(); }

        String encode() {
            SnbtFields result = new SnbtFields();
            result.raw(OBJECTIVES, list(objectives));
            result.raw(SCORES, list(scores));
            result.raw(TEAMS, list(teams));
            if (!slots.empty()) result.raw(SLOTS, slots.toString());
            return result.toString();
        }

        private static String list(Map<String, SnbtFields> rows) {
            StringJoiner values = new StringJoiner(",", "[", "]");
            for (SnbtFields row : rows.values()) values.add(row.toString());
            return values.toString();
        }
    }
}
