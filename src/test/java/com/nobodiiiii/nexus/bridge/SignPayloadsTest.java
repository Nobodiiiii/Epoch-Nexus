package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonParser;
import java.util.Collections;

public final class SignPayloadsTest {
    private static final String SIGN = "{Name:'minecraft:oak_sign',Properties:{rotation:'0',waterlogged:'false'}}";
    private static final String[] LINES = {"{\"text\":\"a\"}", "\"quoted\"", "[\"b\"]", "树\\梢"};

    public static void main(String[] args) throws Exception {
        SnbtFields captured = SnbtFields.parse("{id:'minecraft:sign'}");
        for (int line = 0; line < LINES.length; line++)
            captured.put("Text" + (line + 1), SignPayloads.legacyLiteral(LINES[line]));

        BlockPayloads.Pair canonical = BlockPayloads.convert(SIGN, captured.toString(), "canonical");
        for (String target : new String[]{"1.12.2", "1.16.5", "1.18.2", "1.20.1"}) {
            BlockPayloads.Pair forward = BlockPayloads.convert(canonical.state, canonical.payload, target);
            check(!forward.rejected, "Literal sign rejected by " + target);
            BlockPayloads.Pair returned = BlockPayloads.convert(forward.state, forward.payload, "1.7.10");
            check(!returned.rejected, "Return rejected from " + target);
            SnbtFields legacy = SnbtFields.parse(returned.payload);
            for (int line = 0; line < LINES.length; line++)
                check(LINES[line].equals(legacy.get("Text" + (line + 1))), "Literal line changed in " + target);
        }

        SnbtFields historical = SnbtFields.parse("{id:'minecraft:sign'}");
        historical.put("Text1", "{\"text\":\"already stored\"}");
        BlockPayloads.Pair legacy = BlockPayloads.convert(SIGN, historical.toString(), "1.7.10");
        check("already stored".equals(SnbtFields.parse(legacy.payload).get("Text1")), "Historical canonical text was reinterpreted");

        BlockPayloads.Pair modern = BlockPayloads.convert(canonical.state, canonical.payload, "1.20.1");
        SnbtFields waxed = SnbtFields.parse(modern.payload);
        waxed.raw("is_waxed", "1b");
        SnbtFields restoredTag = preserveThroughLegacy(modern.state, waxed);
        check(restoredTag.integer("is_waxed", 0) == 1, "Waxed sign did not recover on return");
        check(LINES[0].equals(firstLine(restoredTag, "front_text")), "Modern sign was given the parsed component instead of literal text");

        SnbtFields doubleSided = SnbtFields.parse(modern.payload);
        SnbtFields back = doubleSided.compound("back_text");
        String message = SnbtFields.quote(SignPayloads.legacyLiteral("Back"));
        String empty = SnbtFields.quote(SignPayloads.legacyLiteral(""));
        back.raw("messages", "[" + message + "," + empty + "," + empty + "," + empty + "]");
        doubleSided.raw("back_text", back.toString());
        check("Back".equals(firstLine(preserveThroughLegacy(modern.state, doubleSided), "back_text")), "Back text did not recover on return");
    }

    private static SnbtFields preserveThroughLegacy(String state, SnbtFields payload) throws Exception {
        ChunkSnapshot snapshot = new ChunkSnapshot();
        snapshot.sizeY = 16;
        snapshot.palette = Collections.singletonList(state);
        snapshot.runs = new int[]{0, 4096};
        snapshot.blockEntities.put("0", payload.toString());
        snapshot = BlockPayloads.project(snapshot, "1.7.10");
        check("payload_not_equivalent".equals(SnbtFields.parse(snapshot.palette.get(0)).get("NexusMigrationFailure")), "Unsupported sign downgrade was accepted");
        check(payload.toString().equals(snapshot.preservation.payload(0)), "Unsupported sign payload was lost");
        BlockPayloads.Pair restored = BlockPayloads.convert(snapshot.preservation.state(0), snapshot.preservation.payload(0), "1.20.1");
        check(!restored.rejected, "Original sign rejected on return");
        return SnbtFields.parse(restored.payload);
    }

    private static String firstLine(SnbtFields tag, String side) throws Exception {
        String first = SnbtFields.list(tag.compound(side).raw("messages")).get(0);
        String component = SnbtFields.parse("{line:" + first + "}").get("line");
        return new JsonParser().parse(component).getAsJsonObject().get("text").getAsString();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
