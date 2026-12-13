package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Collections;

public final class JukeboxPayloadsTest {
    private static final String CAT = "RecordItem:{id:'minecraft:music_disc_cat',Count:1b,tag:{custom:7L}}";
    private static final String CLOCK = "IsPlaying:0b,RecordStartTick:72L,TickCount:4294967461L";
    private static final String PLAYING = "IsPlaying:1b,RecordStartTick:72L,TickCount:90L";

    public static void main(String[] args) throws Exception {
        SnbtFields legacy = project("1.7.10", "1.20.1", true,
                "RecordItem:{id:'minecraft:record_cat',Count:1b},Record:2257");
        check("minecraft:music_disc_cat".equals(legacy.compound("RecordItem").get("id")), "Historical named disc changed identity");
        check(!legacy.has("Record"), "Historical numeric alias became a second disc");
        check("0b".equals(legacy.raw("IsPlaying")) && "0L".equals(legacy.raw("TickCount")), "Legacy record started playing");
        fallback("1.7.10", "1.20.1", true, "Record:2257");
        fallback("1.7.10", "1.7.10", true, "Record:2257");
        fallback("1.7.10", "1.16.5", true, CAT + ",Record:2256");
        fallback("1.7.10", "1.16.5", true, CAT + ",Record:2257L");

        for (String target : new String[]{"1.12.2", "1.16.5", "1.18.2"}) {
            SnbtFields stopped = project("1.20.1", target, true, CAT + "," + CLOCK + ",ForgeData:{other:8L}");
            check(!stopped.has("IsPlaying") && !stopped.has("TickCount"), "Playback activated through an old tile");
            SnbtFields archive = stopped.compound("ForgeData").compound(JukeboxPayloads.CLOCK);
            check("72L".equals(archive.raw("RecordStartTick")) && "4294967461L".equals(archive.raw("TickCount")),
                    "Stopped counters changed when archived");
            check(archive.keys().size() == 2, "Archive contained a second record or playback flag");
            check("7L".equals(stopped.compound("RecordItem").compound("tag").raw("custom")), "Current record lost metadata");

            stopped.raw("RecordItem", "{id:'minecraft:music_disc_13',Count:1b}");
            SnbtFields replaced = project(target, "1.20.1", true, fields(stopped));
            check("minecraft:music_disc_13".equals(replaced.compound("RecordItem").get("id")), "An earlier disc was restored over a replacement");
            check("0b".equals(replaced.raw("IsPlaying")) && "4294967461L".equals(replaced.raw("TickCount")), "A replaced disc inherited playback");
            check("8L".equals(replaced.compound("ForgeData").raw("other")) && !replaced.compound("ForgeData").has(JukeboxPayloads.CLOCK),
                    "Archive was reactivated or unrelated Forge data changed");

            stopped.remove("RecordItem");
            SnbtFields removed = project(target, "1.20.1", false, fields(stopped));
            check(!removed.has("RecordItem") && "0b".equals(removed.raw("IsPlaying")), "An ejected record or its play state returned");
            fallback(target, "1.7.10", false, fields(stopped));
        }

        SnbtFields defaults = project("1.20.1", "1.7.10", true, CAT + ",IsPlaying:0b,TickCount:0L,RecordStartTick:0L");
        check(defaults.keys().size() == 2, "Default fields were written to a target with no clock");
        fallback("1.20.1", "1.7.10", true, CAT + "," + CLOCK);
        for (String target : new String[]{"1.7.10", "1.12.2", "1.16.5", "1.18.2"})
            fallback("1.20.1", target, true, CAT + "," + PLAYING);
        SnbtFields active = project("1.20.1", "1.20.1", true, CAT + "," + PLAYING);
        check("1b".equals(active.raw("IsPlaying")) && "90L".equals(active.raw("TickCount")), "Active source clock did not survive");
        fallback("1.20.1", "1.20.1", false, PLAYING);
        fallback("1.20.1", "1.20.1", true, CAT + ",IsPlaying:1b,RecordStartTick:99L,TickCount:90L");
        fallback("1.20.1", "1.18.2", false, "IsPlaying:0,TickCount:5L");
        fallback("1.20.1", "1.18.2", false, "IsPlaying:0b,TickCount:5");
        fallback("1.18.2", "1.20.1", false, "ForgeData:{NexusJukeboxClock:{TickCount:5L}}");

        SnbtFields authoritative = project("1.20.1", "1.20.1", false,
                "IsPlaying:0b,TickCount:4L,ForgeData:{NexusJukeboxClock:{RecordStartTick:72L,TickCount:900L}}");
        check("4L".equals(authoritative.raw("TickCount")) && "0L".equals(authoritative.raw("RecordStartTick"))
                && !authoritative.has("ForgeData"), "A stale archive overrode an active native snapshot");
        check(BlockPayloads.cachedBlockEntityRequiresValidation(JukeboxPayloads.ID, false, "", "1.20.1"), "Cached native jukebox bypassed validation");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("RecordPlayer", false, "", "1.7.10"), "Cached old native jukebox bypassed validation");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, "{Name:'minecraft:jukebox'}", "1.16.5"),
                "A parked jukebox could not retry");
    }

    private static ChunkSnapshot snapshot(String version, boolean occupied, String fields) {
        ChunkSnapshot chunk = new ChunkSnapshot();
        chunk.version = version;
        chunk.sizeY = 16;
        chunk.palette = Collections.singletonList("{Name:'minecraft:jukebox',Properties:{has_record:'" + occupied + "'}}");
        chunk.runs = new int[]{0, 4096};
        chunk.blockEntities.put("0", "{id:'minecraft:jukebox'," + fields + "}");
        return chunk;
    }

    private static SnbtFields project(String from, String to, boolean occupied, String fields) throws IOException {
        ChunkSnapshot projected = BlockPayloads.project(snapshot(from, occupied, fields), to);
        check(!SnbtFields.parse(projected.palette.get(0)).has("NexusMigrationFailure"), "Jukebox could not project to " + to);
        return SnbtFields.parse(projected.blockEntities.get("0"));
    }

    private static void fallback(String from, String to, boolean occupied, String fields) throws IOException {
        ChunkSnapshot source = snapshot(from, occupied, fields);
        ChunkSnapshot projected = BlockPayloads.project(source, to);
        check(SnbtFields.parse(projected.palette.get(0)).has("NexusMigrationFailure"), "Invalid jukebox materialized in " + to);
        check(projected.originalPayload(0).equals(source.blockEntities.get("0")), "Fallback did not retain the complete source payload");
    }

    private static String fields(SnbtFields tag) {
        SnbtFields copy = tag.copy();
        copy.remove("id");
        String raw = copy.toString();
        return raw.substring(1, raw.length() - 1);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
