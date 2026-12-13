package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** A standby can decode its own checkpoint copy without opening a native world or a service data connection. */
final class WarmTerrain {
    private static String world = "", dimension = "";
    private static int minSection, maxSection;
    private static Map<ChunkKey,ChunkStore.Versioned> columns = Collections.emptyMap();

    static void load(Path file, String expectedWorld, BridgeFiles bus) {
        Thread reader = new Thread(() -> {
            if (!Files.isRegularFile(file)) return;
            try {
                if (Files.size(file) > 16L * 1024 * 1024) throw new IOException("Oversized standby view");
                JsonObject view;
                try (Reader input = Files.newBufferedReader(file,StandardCharsets.UTF_8)) {
                    view = new JsonParser().parse(input).getAsJsonObject();
                }
                if (!expectedWorld.equals(view.get("worldId").getAsString()) || view.get("checkpoint").isJsonNull()) return;
                String checkpoint = view.get("checkpoint").getAsString();
                bus.diagnostics.put("standbyCheckpoint", checkpoint);
                if (!view.has("terrain") || view.get("terrain").isJsonNull()) return;
                JsonObject terrain = view.getAsJsonObject("terrain");
                if (!checkpoint.equals(terrain.get("checkpoint").getAsString())) return;
                String dim = terrain.get("dimension").getAsString();
                int low = terrain.get("minSection").getAsInt(), high = terrain.get("maxSection").getAsInt();
                JsonArray rows = terrain.getAsJsonArray("columns");
                if (rows.size() > 9) throw new IOException("Oversized standby neighborhood");
                Map<ChunkKey,ChunkStore.Versioned> ready = new HashMap<>();
                for (JsonElement item : rows) {
                    ChunkStore.Versioned row = ChunkStore.JSON.fromJson(item, ChunkStore.Versioned.class);
                    row.chunk.validate();
                    if (!dim.equals(row.chunk.dimension) || row.revision <= 0 || row.chunk.y0 < low*16
                            || row.chunk.y0 + row.chunk.sizeY > high*16) throw new IOException("Invalid standby column");
                    ready.put(row.chunk.key(),row);
                }
                synchronized (WarmTerrain.class) {
                    world=expectedWorld; dimension=dim; minSection=low; maxSection=high; columns=ready;
                }
                bus.diagnostics.put("standbyColumns",ready.size());
            } catch (IOException | RuntimeException failure) { bus.diagnostics.put("standbyViewError",failure.toString()); }
        }, "Epoch Nexus read-only checkpoint warmup");
        reader.setDaemon(true);
        reader.start();
    }

    static synchronized ChunkStore.Versioned take(String id, String dim, int low, int high, ChunkKey key) {
        if (!world.equals(id) || !dimension.equals(dim) || low!=minSection || high!=maxSection) return null;
        return columns.remove(key);
    }

    private WarmTerrain() {}
}
