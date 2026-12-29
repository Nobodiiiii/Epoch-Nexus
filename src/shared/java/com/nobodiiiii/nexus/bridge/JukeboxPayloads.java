package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Matches the portable record stack and the clocks used by the 1.20.1 jukebox. */
public final class JukeboxPayloads {
    public static final String ID = "minecraft:jukebox";
    public static final String CLOCK = "NexusJukeboxClock";
    private static final String OLD_PREFIX = "minecraft:record_", DISC_PREFIX = "minecraft:music_disc_";
    private static final String START = "RecordStartTick", TICKS = "TickCount", PLAYING = "IsPlaying";
    private static final String[] OLD_DISCS = {
            "13", "cat", "blocks", "chirp", "far", "mall", "mellohi", "stal", "strad", "ward", "11", "wait"
    };

    private JukeboxPayloads() {}

    /** Vanilla's redundant numeric writer used these IDs alongside the authoritative stack. */
    public static int legacyRecordId(String disc) {
        for (int i = 0; i < OLD_DISCS.length; i++)
            if ((DISC_PREFIX + OLD_DISCS[i]).equals(disc)) return 2256 + i;
        return 0;
    }

    static boolean project(SnbtFields payload, String target) {
        try {
            normalizeRecordName(payload);
            if (!removeRedundantNumber(payload)) return false;
            boolean nativeClock = payload.has(PLAYING) || payload.has(START) || payload.has(TICKS);
            SnbtFields forge = payload.compound("ForgeData");
            boolean hadArchive = forge.has(CLOCK);
            SnbtFields clock = !nativeClock && hadArchive ? forge.compound(CLOCK) : payload;
            if (clock != payload && (clock.keys().size() != 2 || !clock.has(START) || !clock.has(TICKS))) return false;
            boolean playing = nativeClock && playing(payload);
            long start = counter(clock, START), ticks = counter(clock, TICKS);
            boolean supportsPlayback = GameVersion.supports(target, GameVersion.Feature.JUKEBOX_PLAYBACK);
            if (playing && (!supportsPlayback || !payload.has("RecordItem") || start < 0 || ticks < start)) return false;

            forge.remove(CLOCK);
            if (supportsPlayback) {
                payload.raw(PLAYING, playing ? "1b" : "0b");
                payload.raw(START, start + "L");
                payload.raw(TICKS, ticks + "L");
            } else {
                payload.remove(PLAYING);
                payload.remove(START);
                payload.remove(TICKS);
                if (start != 0 || ticks != 0) {
                    // 1.7 does not save ForgeData. Newer old adapters can store these inert counters.
                    if ("1.7.10".equals(target)) return false;
                    SnbtFields archived = new SnbtFields();
                    archived.raw(START, start + "L");
                    archived.raw(TICKS, ticks + "L");
                    forge.raw(CLOCK, archived.toString());
                }
            }
            if (hadArchive || forge.has(CLOCK)) payload.raw("ForgeData", forge.empty() ? null : forge.toString());
            return true;
        } catch (IOException | NumberFormatException malformed) {
            return false;
        }
    }

    private static void normalizeRecordName(SnbtFields payload) throws IOException {
        if (!payload.has("RecordItem")) return;
        SnbtFields item = payload.compound("RecordItem");
        String name = item.get("id");
        if (!name.startsWith(OLD_PREFIX)) return;
        String canonical = DISC_PREFIX + name.substring(OLD_PREFIX.length());
        if (legacyRecordId(canonical) == 0) return;
        item.put("id", canonical);
        payload.raw("RecordItem", item.toString());
    }

    private static boolean removeRedundantNumber(SnbtFields payload) throws IOException {
        if (!payload.has("Record")) return true;
        String number = payload.raw("Record");
        if (!number.matches("[-+]?[0-9]+")) return false;
        int id = Integer.parseInt(number);
        if (payload.has("RecordItem")) {
            int expected = legacyRecordId(payload.compound("RecordItem").get("id"));
            if (expected == 0 || id != expected) return false;
        } else if (id != 0) {
            // Without a named stack or the original world registry, the number is ambiguous.
            return false;
        }
        payload.remove("Record");
        return true;
    }

    private static boolean playing(SnbtFields tag) throws IOException {
        if (!tag.has(PLAYING)) return false;
        String raw = tag.raw(PLAYING);
        if (raw.equals("1b") || raw.equals("1B")) return true;
        if (raw.equals("0b") || raw.equals("0B")) return false;
        throw new IOException("Invalid jukebox playback flag");
    }

    private static long counter(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key)) return 0;
        String raw = tag.raw(key);
        if (!raw.matches("[-+]?[0-9]+[lL]")) throw new IOException("Invalid jukebox counter " + key);
        return Long.parseLong(raw.substring(0, raw.length() - 1));
    }
}
