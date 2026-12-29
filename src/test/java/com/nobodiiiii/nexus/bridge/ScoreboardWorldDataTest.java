package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.StringJoiner;

public final class ScoreboardWorldDataTest {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5", TRAILS = "1.20.1";
    private static final String CRITERION = "minecraft.custom:minecraft.jump";
    private static final String STYLED = "{\"text\":\"Jump\",\"color\":\"red\",\"extra\":[{\"text\":\" now\"}]}";
    private static final String ROSE = "{\"text\":\"[Rose]\",\"color\":\"light_purple\"}";

    public static void main(String[] args) throws Exception {
        legacyEditsAndResiduals();
        replacedObjectiveCannotRecoverFormerFields();
        nativeCriterionAlias();
        currentModernCaptionWithUnsupportedFallback();
        unrepresentableNames();
        scoreFormats();
    }

    private static void scoreFormats() throws Exception {
        String authored = nativeExample().replace("RenderType:'hearts'", "RenderType:'hearts',display_auto_update:1b,format:{type:'minecraft:blank'}")
                .replace("Score:8,", "Score:8,format:{type:'minecraft:blank'},display:" + SnbtFields.quote(ROSE) + ",");
        String source = ScoreboardWorldData.capture(authored, "1.21.1", null);
        for (String version : GameVersion.targets("1.21.1")) {
            var projection = ScoreboardWorldData.project(source, version, "dummy"::equals);
            check(!projection.body.contains("format") && !projection.body.contains("display_auto_update"), "Leaked 1.21 score fields");
            var board = SnbtFields.parse(projection.body);
            var returned = SnbtFields.parse(ScoreboardWorldData.capture(board.toString(), version, projection.witness));
            var ana = row(returned, "PlayerScores", "Ana");
            var jumps = row(returned, "Objectives", "jumps");
            check(jumps.integer("display_auto_update", 0) == 1 && jumps.has("format") && ana.has("format")
                    && ROSE.equals(ana.get("display")), "Lost score format via " + version);
            var edited = row(board, "PlayerScores", "Ana");
            edited.number("Score", 9);
            board.raw("PlayerScores", list(edited));
            var latest = SnbtFields.parse(ScoreboardWorldData.capture(board.toString(), version, projection.witness));
            var score = row(latest, "PlayerScores", "Ana");
            check(score.integer("Score", 0) == 9 && !score.has("format") && !score.has("display"), "Reused a stale score witness");
        }
    }

    private static void legacyEditsAndResiduals() throws Exception {
        String original = ScoreboardWorldData.capture(nativeExample(), TRAILS, null);
        ScoreboardWorldData.Projection projection = ScoreboardWorldData.project(original, NUMERIC, "dummy"::equals);
        SnbtFields visible = SnbtFields.parse(projection.body);
        SnbtFields objective = row(visible, "Objectives", "jumps");
        check(objective.get("CriteriaName").equals("dummy") && objective.get("DisplayName").equals("Jump now")
                && !objective.has("RenderType"), "The 1.7.10 board did not receive an editable objective");
        SnbtFields team = row(visible, "Teams", "rose");
        check(team.get("Prefix").equals("[Rose]") && !team.has("TeamColor") && !team.has("MemberNamePrefix"),
                "The 1.7.10 board received a modern team field");
        check(!visible.compound("DisplaySlots").has("slot_8") && !row(visible, "PlayerScores", "Ana").has("Locked"),
                "The 1.7.10 board received a modern slot or score lock");

        SnbtFields old = visible.copy();
        team.put("Prefix", "[New]");
        team.raw("Players", "[\"Ben\"]");
        old.raw("Teams", list(team)); // The second source team was removed.
        SnbtFields ana = row(old, "PlayerScores", "Ana");
        SnbtFields ben = row(old, "PlayerScores", "Ben");
        ben.number("Score", 31);
        old.raw("PlayerScores", list(ana, ben)); // The removed objective and its score must stay removed.
        old.raw("Objectives", list(objective));
        old.raw("DisplaySlots", "{slot_0:\"jumps\"}");
        SnbtFields returned = SnbtFields.parse(ScoreboardWorldData.capture(old.toString(), NUMERIC, projection.witness));
        SnbtFields restored = row(returned, "Objectives", "jumps");
        check(restored.get("DisplayName").equals(STYLED) && restored.get("CriteriaName").equals(CRITERION)
                && restored.get("RenderType").equals("hearts"), "Untouched modern objective fields were lost");
        SnbtFields current = row(returned, "Teams", "rose");
        check(ItemMetadata.plain(current.get("MemberNamePrefix")).equals("[New]")
                && current.get("TeamColor").equals("gold") && current.raw("Players").equals("[\"Ben\"]")
                && current.get("MemberNameSuffix").equals(ROSE), "Team witness overwrote a prefix or membership edit");
        check(row(returned, "PlayerScores", "Ben").integer("Score", 0) == 31
                && !row(returned, "PlayerScores", "Ben").has("Locked")
                && row(returned, "PlayerScores", "Ana").integer("Locked", 0) == 1,
                "An edited score was overwritten or an unchanged lock was lost");
        check(SnbtFields.list(returned.raw("Teams")).size() == 1 && SnbtFields.list(returned.raw("Objectives")).size() == 1
                && SnbtFields.list(returned.raw("PlayerScores")).size() == 2,
                "A current native deletion was replaced by older content");
        SnbtFields slots = returned.compound("DisplaySlots");
        check(slots.get("slot_0").equals("jumps") && slots.get("slot_8").equals("jumps") && !slots.has("slot_9"),
                "The native slot edit or unsupported slot failed to return");

        ScoreboardWorldData.Projection named = ScoreboardWorldData.project(original, NAMED, "dummy"::equals);
        SnbtFields namedBody = SnbtFields.parse(named.body);
        check(row(namedBody, "Teams", "rose").get("TeamColor").equals("gold")
                && namedBody.compound("DisplaySlots").get("slot_8").equals("jumps"), "1.12 dropped supported data");
    }

    private static void replacedObjectiveCannotRecoverFormerFields() throws Exception {
        String original = ScoreboardWorldData.capture(nativeExample(), TRAILS, null);
        ScoreboardWorldData.Projection projected = ScoreboardWorldData.project(original, NAMED, "dummy"::equals);
        SnbtFields legacy = SnbtFields.parse(projected.body);
        SnbtFields replacement = row(legacy, "Objectives", "jumps");
        replacement.put("DisplayName", "A new board");
        replacement.put("RenderType", "integer");
        legacy.raw("Objectives", list(replacement, row(legacy, "Objectives", "old")));
        SnbtFields returned = SnbtFields.parse(ScoreboardWorldData.capture(legacy.toString(), NAMED, projected.witness));
        SnbtFields current = row(returned, "Objectives", "jumps");
        check(current.get("CriteriaName").equals("dummy") && current.get("RenderType").equals("integer")
                && ItemMetadata.plain(current.get("DisplayName")).equals("A new board"),
                "A same-name replacement inherited the former display or criterion");

        projected = ScoreboardWorldData.project(original, NUMERIC, "dummy"::equals);
        legacy = SnbtFields.parse(projected.body);
        replacement = row(legacy, "Objectives", "jumps");
        replacement.put("DisplayName", "A new board");
        legacy.raw("Objectives", list(replacement, row(legacy, "Objectives", "old")));
        returned = SnbtFields.parse(ScoreboardWorldData.capture(legacy.toString(), NUMERIC, projected.witness));
        check(!returned.compound("DisplaySlots").has("slot_8") && returned.compound("DisplaySlots").has("slot_9"),
                "The same-name replacement inherited a display slot that was hidden on 1.7.10");
    }

    private static void currentModernCaptionWithUnsupportedFallback() throws Exception {
        String caption = "{\"translate\":\"nexus.score\",\"fallback\":\"Available\",\"color\":\"green\"}";
        String authored = "{Objectives:[{Name:'c',CriteriaName:'dummy',DisplayName:" + SnbtFields.quote(caption) + "}]}";
        ScoreboardWorldData.Projection nether = ScoreboardWorldData.project(authored, NETHER, "dummy"::equals);
        SnbtFields board = SnbtFields.parse(nether.body);
        SnbtFields row = row(board, "Objectives", "c");
        check(ItemMetadata.plain(row.get("DisplayName")).equals("Available"), "Fallback caption did not reach 1.16.5");
        // Native component JSON may write either the bare string or its object spelling.
        row.put("DisplayName", "\"Available\"");
        board.raw("Objectives", list(row));
        SnbtFields restored = SnbtFields.parse(ScoreboardWorldData.capture(board.toString(), NETHER, nether.witness));
        check(row(restored, "Objectives", "c").get("DisplayName").equals(caption), "The untouched modern caption was lost");
        String nextTitle = "1234567890123456789012345678901\ud83d\udd25";
        row.put("DisplayName", "{\"text\":\"" + nextTitle + "\"}");
        board.raw("Objectives", list(row));
        ScoreboardWorldData.Projection truncated = ScoreboardWorldData.project(board.toString(), NAMED, "dummy"::equals);
        check(row(SnbtFields.parse(truncated.body), "Objectives", "c").get("DisplayName").length() == 31,
                "Truncation split a Unicode surrogate pair");
        String returned = ScoreboardWorldData.capture(truncated.body, NAMED, truncated.witness);
        check(ItemMetadata.plain(row(SnbtFields.parse(returned), "Objectives", "c").get("DisplayName")).equals(nextTitle),
                "The original caption did not return after shortening for 1.12");
    }

    private static void nativeCriterionAlias() throws Exception {
        String original = ScoreboardWorldData.capture(nativeExample(), TRAILS, null);
        ScoreboardWorldData.Projection old = ScoreboardWorldData.project(original, NAMED,
                candidate -> "dummy".equals(candidate) || "stat.jump".equals(candidate));
        check(row(SnbtFields.parse(old.body), "Objectives", "jumps").get("CriteriaName").equals("stat.jump"),
                "A registered equivalent old criterion was replaced by dummy");
        SnbtFields collected = SnbtFields.parse(ScoreboardWorldData.capture(old.body, NAMED, null));
        check(row(collected, "Objectives", "jumps").get("CriteriaName").equals(CRITERION),
                "The old criterion did not reach the portable identity");
    }

    private static void unrepresentableNames() throws Exception {
        String modern = ScoreboardWorldData.capture(nativeExample().replace("jumps", "too_long_for_the_old_native_board"), TRAILS, null);
        ScoreboardWorldData.Projection old = ScoreboardWorldData.project(modern, NETHER, "dummy"::equals);
        check(SnbtFields.list(SnbtFields.parse(old.body).raw("Objectives")).isEmpty(), "A name was shortened to an unsafe identity");
        check(ScoreboardWorldData.capture(old.body, NETHER, old.witness).equals(modern), "An untouched opaque scoreboard was lost");
        String edited = "{Objectives:[{Name:'new',CriteriaName:'dummy',DisplayName:'{\"text\":\"New\"}'}]}";
        SnbtFields returned = SnbtFields.parse(ScoreboardWorldData.capture(edited, NETHER, old.witness));
        check(row(returned, "Objectives", "new").get("CriteriaName").equals("dummy")
                && SnbtFields.list(returned.raw("Objectives")).size() == 1, "Opaque data overwrote a newer native board");
    }

    private static String nativeExample() {
        return "{Objectives:[{Name:'jumps',CriteriaName:'" + CRITERION + "',DisplayName:" + SnbtFields.quote(STYLED)
                + ",RenderType:'hearts'},{Name:'old',CriteriaName:'dummy',DisplayName:'{\"text\":\"Old\"}',RenderType:'integer'}],"
                + "PlayerScores:[{Name:'Ana',Objective:'jumps',Score:8,Locked:1b},{Name:'Ben',Objective:'jumps',Score:9,Locked:1b},"
                + "{Name:'Gone',Objective:'old',Score:5,Locked:0b}],"
                + "Teams:[{Name:'rose',DisplayName:'{\"text\":\"Roses\"}',MemberNamePrefix:" + SnbtFields.quote(ROSE)
                + ",MemberNameSuffix:" + SnbtFields.quote(ROSE) + ",TeamColor:'gold',AllowFriendlyFire:0b,SeeFriendlyInvisibles:1b,"
                + "Players:['Ana','Ben']},{Name:'old',DisplayName:'{\"text\":\"Old\"}',Players:['Gone']}],"
                + "DisplaySlots:{slot_1:'jumps',slot_8:'jumps',slot_9:'old'}}";
    }

    private static SnbtFields row(SnbtFields body, String field, String name) throws IOException {
        for (String raw : SnbtFields.list(body.raw(field))) {
            SnbtFields row = SnbtFields.parse(raw);
            if (row.get("Name").equals(name)) return row;
        }
        throw new AssertionError("Missing scoreboard row " + name);
    }

    private static String list(SnbtFields... rows) {
        StringJoiner result = new StringJoiner(",", "[", "]");
        for (SnbtFields row : rows) result.add(row.toString());
        return result.toString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
