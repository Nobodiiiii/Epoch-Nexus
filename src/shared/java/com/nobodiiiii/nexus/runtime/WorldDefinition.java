package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** Creation settings stored independently of the native projection's level.dat. */
public final class WorldDefinition {
    private static final Map<String,Integer> FIELDS = Map.ofEntries(
        Map.entry("GameType", 3), Map.entry("hardcore", 1), Map.entry("allowCommands", 1), Map.entry("Difficulty", 1),
        Map.entry("DifficultyLocked", 1), Map.entry("SpawnX", 3), Map.entry("SpawnY", 3), Map.entry("SpawnZ", 3),
        Map.entry("SpawnAngle", 5), Map.entry("BorderCenterX", 6), Map.entry("BorderCenterZ", 6), Map.entry("BorderSize", 6),
        Map.entry("BorderSizeLerpTarget", 6), Map.entry("BorderSizeLerpTime", 4), Map.entry("BorderSafeZone", 6),
        Map.entry("BorderDamagePerBlock", 6), Map.entry("BorderWarningBlocks", 3), Map.entry("BorderWarningTime", 3),
        Map.entry("GameRules", 10));

    static JsonObject nativeDefinition(Path level) throws IOException {
        return nativeDefinition(LevelNbt.read(level).root().compound("Data"));
    }

    static JsonObject nativeDefinition(LevelNbt.Compound data) {
        JsonObject fields = new JsonObject();
        FIELDS.forEach((name, kind) -> {
            LevelNbt.Tag tag = data.field(name);
            if (tag != null && tag.kind() == kind) fields.addProperty(name, Base64.getEncoder().encodeToString(tag.payload()));
        });
        byte[] seed = data.field("WorldGenSettings") == null ? data.get("RandomSeed", 4) : data.compound("WorldGenSettings").get("seed", 4);
        return object("seed", ByteBuffer.wrap(seed).getLong(), "fields", fields);
    }

    static JsonObject remember(JournalTables db, Path source, JsonElement profile) throws IOException {
        byte[] previous = db.row("SELECT definition FROM @world").bytes(0);
        if (previous != null && previous.length != 0) return parse(previous).getAsJsonObject();
        Path level = source.resolve("level.dat");
        boolean configured = profile.isJsonObject() && profile.getAsJsonObject().size() > 0;
        JsonObject definition;
        if (Files.isRegularFile(level)) definition = nativeDefinition(level);
        else if (configured) definition = object("seed", profile.getAsJsonObject().get("seed"), "fields", new JsonObject());
        else throw new IllegalArgumentException("Initial world definition is not yet available");
        if (configured) definition = overlay(definition, profile.getAsJsonObject().getAsJsonObject("values"));
        db.update("UPDATE @world SET definition=? WHERE definition IS NULL", encode(definition));
        return definition;
    }

    static JsonObject current(JournalTables db) {
        return db.transaction(false, () -> {
            var row = db.row("SELECT selected,definition FROM @world");
            if (row == null || row.bytes(1) == null || row.bytes(1).length == 0)
                throw new IllegalArgumentException("World definition is not ready");
            var definition = parse(row.bytes(1)).getAsJsonObject();
            String selected = row.string(0);
            if (selected == null || selected.isEmpty()) return definition;
            var snapshot = compressed(WorldStore.findCheckpoint(db, selected).snapshot()).getAsJsonObject();
            return overlay(definition, snapshot.getAsJsonObject("settings").getAsJsonObject("values"));
        });
    }

    static JsonObject overlay(JsonObject definition, JsonObject settings) {
        JsonObject result = definition.deepCopy(), fields = result.getAsJsonObject("fields");
        if (settings == null) return result;
        for (var item : settings.entrySet()) {
            int kind = FIELDS.getOrDefault(item.getKey(), 0);
            JsonElement value = item.getValue();
            byte[] bytes = switch (kind) {
                case 1 -> {
                    long n = asLong(value);
                    if (n < Byte.MIN_VALUE || n > Byte.MAX_VALUE) throw new IllegalArgumentException("World setting outside byte range: " + item.getKey());
                    yield new byte[]{(byte) n};
                }
                case 3 -> ByteBuffer.allocate(4).putInt(Math.toIntExact(asLong(value))).array();
                case 4 -> ByteBuffer.allocate(8).putLong(asLong(value)).array();
                case 5 -> ByteBuffer.allocate(4).putFloat((float) asDouble(value)).array();
                case 6 -> ByteBuffer.allocate(8).putDouble(asDouble(value)).array();
                default -> null;
            };
            if (bytes != null) fields.addProperty(item.getKey(), Base64.getEncoder().encodeToString(bytes));
        }
        return result;
    }

    private static long asLong(JsonElement value) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) return value.getAsBoolean() ? 1 : 0;
        if (jsonNumber(value)) return value.getAsBigDecimal().toBigInteger().longValueExact();
        return Long.parseLong(value.getAsString().strip());
    }

    private static double asDouble(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()
            ? (value.getAsBoolean() ? 1 : 0) : value.getAsDouble();
    }

    public static void apply(LevelNbt.Compound data, JsonObject definition) {
        for (var item : definition.getAsJsonObject("fields").entrySet()) {
            Integer kind = FIELDS.get(item.getKey());
            if (kind != null) {
                String raw = item.getValue().getAsString();
                if (raw.length() % 4 != 0) throw new IllegalArgumentException("Invalid world setting Base64");
                data.set(item.getKey(), kind, Base64.getDecoder().decode(raw));
            }
        }
    }

    private WorldDefinition() {}
}
