package com.nobodiiiii.nexus.bridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Map and scoreboard data in an ordinary leased world checkpoint. */
public final class WorldFileData {
    private static final AtomicLong CAPTURES = new AtomicLong();
    private static final int MAP_BODY_LIMIT = 512 * 1024;
    private static final int MAP_RECORD_LIMIT = 256 * 1024;
    private static final int SCOREBOARD_LIMIT = 4 * 1024 * 1024;
    private static final int CHECKPOINT_LIMIT = 36 * 1024 * 1024;
    private static final String EMPTY_SCOREBOARD = "{Objectives:[],PlayerScores:[],Teams:[],DisplaySlots:{}}";

    public long sequence;
    public int mapHighWater = -1;
    /** Canonical map SNBT compressed individually to keep full canvases out of the wire format. */
    public Map<Integer, String> maps = new TreeMap<Integer, String>();
    public String scoreboard;

    /** Version-specific inner NBT compounds. */
    public static final class Native {
        public int mapHighWater = -1;
        public Map<Integer, String> maps = new TreeMap<Integer, String>();
        public String scoreboard;
    }

    public static final class Carry {
        public Native applied;
        public Map<Integer, String> mapWitnesses = new TreeMap<Integer, String>();
        public Map<Integer, String> parkedMaps = new TreeMap<Integer, String>();
        public String scoreboardWitness;

        /** Keep the applied IDs and allocation fence for the next native capture. */
        public void rememberApplied() {
            applied.maps.replaceAll((id, body) -> "");
            applied.scoreboard = null;
        }
    }

    public static final class Projection {
        public final Native nativeFiles = new Native();
        public final Carry carry = new Carry();

        private Projection() { carry.applied = nativeFiles; }
    }

    public static WorldFileData capture(String version, Native nativeFiles, Carry carry) throws IOException {
        WorldFileData result = new WorldFileData();
        result.sequence = CAPTURES.incrementAndGet();
        result.mapHighWater = nativeFiles.mapHighWater;
        if (carry != null) {
            result.maps.putAll(carry.parkedMaps);
            result.mapHighWater = Math.max(result.mapHighWater, carry.applied.mapHighWater);
        }
        for (Map.Entry<Integer, String> entry : nativeFiles.maps.entrySet()) {
            int id = entry.getKey();
            result.mapHighWater = Math.max(result.mapHighWater, id);
            if (carry != null && id <= carry.applied.mapHighWater
                    && !carry.applied.maps.containsKey(id)) continue;
            String witness = carry == null ? null : carry.mapWitnesses.get(id);
            result.maps.put(id, pack(MapWorldData.capture(entry.getValue(), version, witness)));
        }
        String board = nativeFiles.scoreboard == null ? EMPTY_SCOREBOARD : nativeFiles.scoreboard;
        result.scoreboard = ScoreboardWorldData.capture(board, version, carry == null ? null : carry.scoreboardWitness);
        result.validate();
        return result;
    }

    public static Projection project(WorldFileData source, String target, Predicate<String> targetCriterion) throws IOException {
        source.validate();
        Projection result = new Projection();
        result.nativeFiles.mapHighWater = source.mapHighWater;
        for (Map.Entry<Integer, String> entry : source.maps.entrySet()) {
            int id = entry.getKey();
            MapWorldData.Projection map = MapWorldData.project(unpack(entry.getValue()), target);
            if (map.body == null) result.carry.parkedMaps.put(id, entry.getValue());
            else {
                result.nativeFiles.maps.put(id, map.body);
                if (map.witness != null) result.carry.mapWitnesses.put(id, map.witness);
            }
        }
        ScoreboardWorldData.Projection board = ScoreboardWorldData.project(source.scoreboard, target, targetCriterion);
        result.nativeFiles.scoreboard = board.body;
        result.carry.scoreboardWitness = board.witness;
        return result;
    }

    void validate() throws IOException {
        if (sequence <= 0 || mapHighWater < -1 || maps == null || scoreboard == null
                || scoreboard.length() > SCOREBOARD_LIMIT || !scoreboard.startsWith("{") || !scoreboard.endsWith("}"))
            throw new IOException("Invalid checkpoint map or scoreboard dataset");
        long size = scoreboard.length();
        for (Map.Entry<Integer, String> entry : maps.entrySet()) {
            if (entry.getKey() == null || entry.getKey() < 0 || entry.getKey() > mapHighWater
                    || entry.getValue() == null || entry.getValue().isEmpty() || entry.getValue().length() > MAP_RECORD_LIMIT)
                throw new IOException("Invalid checkpoint map entry");
            size += entry.getValue().length();
        }
        if (size > CHECKPOINT_LIMIT) throw new IOException("Map and scoreboard checkpoint is too large");
    }

    private static String pack(String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        if (data.length > MAP_BODY_LIMIT) throw new IOException("Map payload is too large");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) { gzip.write(data); }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static String unpack(String packed) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(packed)))) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int length; (length = gzip.read(buffer)) != -1;) {
                if (length > MAP_BODY_LIMIT - bytes.size()) throw new IOException("Expanded map payload is too large");
                bytes.write(buffer, 0, length);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid checkpoint map encoding", invalid); }
    }
}
