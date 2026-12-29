package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldService;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.WorldStore.*;

/** Standalone unit and integration tests, requiring only Java 17 and an isolated world journal. */
public final class WorldRuntimeTest {

    public static void main(String[] args) throws Exception {
        Path sandbox = Files.createTempDirectory("nexus-world-runtime-test-");
        try {
            testJournalTablesAndCanonicalEncoding();
            testJournalRecovery(Files.createDirectory(sandbox.resolve("crash")));
            testConflictsAndCheckpoints(Files.createDirectory(sandbox.resolve("checkpoints")));
            testFrozenActorAndTickPages(Files.createDirectory(sandbox.resolve("pages")));
            System.out.println("WorldRuntimeTest: 4 passed");
        } finally {
            try (var paths = Files.walk(sandbox)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void testJournalTablesAndCanonicalEncoding() throws IOException {
        JsonObject object = object("z", 1e23, "x", 1e-5, "quote", "\"\n", "large", Long.MAX_VALUE, "😀", "é\u007f", "日", -0.0);
        String canonical = new String(encode(object), StandardCharsets.US_ASCII);
        check(canonical.equals("{\"large\":9223372036854775807,\"quote\":\"\\\"\\n\",\"x\":1e-05,\"z\":1e+23,\"\\u65e5\":-0.0,\"\\ud83d\\ude00\":\"\\u00e9\\u007f\"}"),
            "canonical JSON: " + canonical);
        check(new String(encode(value(7.120236347223045e-307)), StandardCharsets.US_ASCII).equals("7.120236347223045e-307"),
            "canonical float near an asymmetric rounding boundary");
    }


    private static void testJournalRecovery(Path root) throws IOException {
        String world = UUID.randomUUID().toString();
        initialize(root, world);
        Path journal = root.resolve(DATABASE);
        long committed = Files.size(journal);
        Files.write(journal, new byte[]{0x4e, 0x58, 0x4a}, java.nio.file.StandardOpenOption.APPEND);
        try (var db = connect(root)) {
            check(state(db).world().equals(world), "Partial record recovered the last complete transaction");
            check(Files.size(journal) == committed + 3, "Opening a world never rewrites the journal");
        }
        check(Files.size(journal) == committed, "Partial record was removed on close");
        byte[] damaged = Files.readAllBytes(journal);
        damaged[damaged.length - 1] ^= 1;
        Path corrupt = Files.createDirectory(root.resolve("corrupt"));
        Files.write(corrupt.resolve(DATABASE), damaged);
        try {
            connect(corrupt).close();
            throw new AssertionError("Checksum corruption must fail closed");
        } catch (java.io.UncheckedIOException expected) {
            check(expected.getMessage().contains("checksum"), "Checksum failure identifies the damaged record");
        }
    }

    private static void testConflictsAndCheckpoints(Path root) throws Exception {
        String world = UUID.randomUUID().toString();
        initialize(root, world);
        try (JournalTables db = connect(root); JournalTables other = connect(root)) {
            call(db, "transfer", object("expected", 0, "owner", "source"));
            JsonObject stone = terrain(1, 0, "1.12.2", "source", "minecraft:stone");
            JsonObject glass = terrain(1, 0, "1.12.2", "source", "minecraft:glass");
            String stage = stage(db, "source", 1, stone), changed = stage(db, "source", 1, glass);
            String unrelated = stage(db, "source", 1, terrain(2, 0, "1.12.2", "source", "minecraft:sand"));
            check(commit(db, "source", 1, stage, 0) == 1, "first column commit");
            JsonObject broken = object("owner", "source", "epoch", 1, "writes",
                array(object("stage", unrelated, "expected", 0), object("stage", changed, "expected", 0)));
            expectConflict(() -> call(db, "commit", broken), "Stale chunk revision");
            check(state(other).head() == 1 && call(other, "revision", object("x", 2, "z", 0)).getAsLong() == 0,
                "conflicting batch rolls back all changes");
            String checkpoint = call(db, "save", object("owner", "source", "epoch", 1, "root", "1", "snapshot", snapshot(1, 4))).getAsString();
            check(commit(db, "source", 1, changed, 1) == 2, "subsequent column revision");
            JsonObject pinned = object("x", 1, "z", 0, "minSection", 0, "maxSection", 16, "shadowCheckpoint", checkpoint);
            check(number(call(other, "read", pinned).getAsJsonObject(), "revision") == 1, "shadow pinned to checkpoint");
            check(call(db, "restore", object("owner", "source", "epoch", 1, "id", checkpoint)).getAsBoolean(), "checkpoint restore");
            check(state(other).head() == 1 && commit(db, "source", 1, changed, 1) == 3, "restore preserves monotone revision clock");
            JsonArray diff = call(other, "revisionChanges", object("keys", array(array(1, 0, 1)))).getAsJsonArray();
            check(diff.get(0).equals(array(3, true, false)), "revisions include section changes");
            call(db, "transfer", object("expected", 1, "owner", "target", "transactionId", "test"));
            expectConflict(() -> commit(other, "source", 1, stage, 3), "Writer lease expired");
            expectConflict(() -> call(other, "read", object("x", 1, "z", 0, "shadowCheckpoint", "", "shadowRevision", 1, "shadowEpoch", 1)),
                "Private projection read boundary is stale");
        }
    }


    private static void testFrozenActorAndTickPages(Path root) throws Exception {
        initialize(root, UUID.randomUUID().toString());
        try (JournalTables db = connect(root)) {
            call(db, "transfer", object("expected", 0, "owner", "source"));
            JsonObject first = object("uuid", UUID.randomUUID().toString(), "type", "minecraft:end_crystal", "payload", "{Age:0}");
            JsonObject second = object("uuid", UUID.randomUUID().toString(), "type", "minecraft:ender_dragon", "payload", "{}");
            JsonArray ticks = array(object("id", "minecraft:fire", "time", 20));
            JsonObject actors = object("dimension", END, "x", 1, "z", 2, "kind", "actors", "records", array(first, second));
            JsonObject scheduled = object("dimension", END, "x", 1, "z", 2, "kind", "ticks", "records", ticks);
            long head = call(db, "putPages", object("owner", "source", "epoch", 1, "pages", array(actors, scheduled),
                "reportRevision", true)).getAsLong();
            JsonObject read = object("dimension", END, "keys", array(array(1, 2), array(3, 4)), "budget", 65536,
                "domains", array(3, 1), "knownActors", array(null, null), "actorDelta", true,
                "expectedHead", head, "expectedEpoch", 1);
            JsonObject baseline = call(db, "getObjectPages", read).getAsJsonObject();
            JsonArray row = baseline.getAsJsonArray("rows").get(0).getAsJsonArray();
            check(row.get(0).getAsJsonArray().size() == 2 && row.get(1).equals(ticks), "frozen actor and tick rows");
            check(baseline.getAsJsonArray("rows").get(1).equals(array(null, false)), "absent and unread page states differ");
            read.add("knownActors", baseline.get("actorViews"));
            check(call(db, "getObjectPages", read).getAsJsonObject().getAsJsonArray("rows").get(0)
                .getAsJsonArray().get(0).getAsString().equals("reuse"), "unchanged actor view reused");
            first.addProperty("payload", "{Age:1}");
            actors.add("records", array(first));
            actors.add("keepActors", array(second.get("uuid")));
            long changed = call(db, "putPagesWithDormantActors", object("owner", "source", "epoch", 1,
                "pages", array(actors), "reportRevision", true)).getAsLong();
            expectConflict(() -> call(db, "getObjectPages", read), "World changed while reading frozen object pages");
            read.addProperty("expectedHead", changed);
            JsonArray update = call(db, "getObjectPages", read).getAsJsonObject().getAsJsonArray("rows").get(0)
                .getAsJsonArray().get(0).getAsJsonObject().getAsJsonArray("delta");
            check(update.equals(array(first)), "delta yields changed actor and keeps dormant actor");
            JsonObject ids = object("dim", END, "expectedHead", changed, "expectedEpoch", 1, "ids", array(first.get("uuid"), second.get("uuid")));
            JsonObject identities = call(db, "dragonFightActors", ids).getAsJsonObject();
            check(number(identities.getAsJsonObject(string(first, "uuid")), "revision") == changed
                && number(identities.getAsJsonObject(string(second, "uuid")), "revision") < changed, "dragon fight membership at frozen cut");
        }
    }




    private static JsonObject terrain(int x, int z, String version, String instance, String block) {
        return object("chunkX", x, "chunkZ", z, "version", version, "sourceInstance", instance, "y0", 0,
            "palette", array(block), "runs", array(0, 4096), "biomes", object("palette", array("minecraft:plains"), "runs", array(0, 1024)),
            "appearanceSources", new JsonObject());
    }

    private static JsonObject snapshot(long sequence, int high) {
        return object("schema", 3, "version", "1.20.1", "dimension", OVERWORLD, "x", 1.0, "y", 8.0, "z", 1.0,
            "settings", object("values", new JsonObject()), "extras", object("worldFiles",
                object("sequence", sequence, "mapHighWater", high, "maps", new JsonObject(), "scoreboard", "{}")));
    }

    private static String stage(JournalTables db, String owner, long epoch, JsonObject chunk) {
        return call(db, "stage", object("owner", owner, "epoch", epoch, "chunk", chunk)).getAsString();
    }

    private static long commit(JournalTables db, String owner, long epoch, String stage, long expected) {
        return call(db, "commit", object("owner", owner, "epoch", epoch,
            "writes", array(object("stage", stage, "expected", expected)))).getAsLong();
    }

    private static JsonElement call(JournalTables db, String operation, JsonObject arguments) {
        return WorldStore.operate(db, operation, arguments, UUID.randomUUID().toString(), null);
    }

    private static void expectConflict(Runnable fail, String message) {
        try {
            fail.run();
            throw new AssertionError("Expected conflict: " + message);
        } catch (WorldStore.Conflict expected) {
            check(expected.getMessage().startsWith(message), "conflict detail " + expected.getMessage());
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
