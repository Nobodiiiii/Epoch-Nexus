package com.nobodiiiii.nexus.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.ChunkSnapshot;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.ChunkWriteQueue;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.protocol.InputEdge;
import com.nobodiiiii.nexus.protocol.InputState;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

public final class ZonePreparedHandoffTest {
    public static void main(String[] args) throws Exception {
        try (var f = new Fixture()) { normal(f); }
        inputContinuity();
        authenticatedControl();
        try (var f = new Fixture()) { benchmark(f); }
        try (var f = new Fixture()) { observerClock(f); }
        System.out.println("PASS prepared CAS, exclusive routing, input continuity and authenticated control");
    }

    private static void normal(Fixture f) throws Exception {
        var ticket = f.ticket(true, 1);
        long before = f.db.database.commits;
        long bytes = Files.size(f.root.resolve(WorldStore.DATABASE));
        var seal = f.seal(ticket, 10);
        var wrong = new ZonePreparedHandoff.TargetPrepared(ticket, 11, seal.snapshotHash(), 1);
        try { f.commit(seal, wrong); throw new AssertionError("mismatched cutoff committed"); }
        catch (WorldStore.Conflict expected) {}
        check(f.db.database.commits == before && f.main.writable() && !f.special.writable(), "rejected proof cannot change authority");
        var grant = f.cross(ticket, 10);
        check(f.db.database.commits - before == 1 && Files.size(f.root.resolve(WorldStore.DATABASE)) == bytes,
            "ordinary prepared CAS must commit exactly once in memory without a write");
        System.out.printf("PREPARED_CAS normal-commit memoryCommits=%d%n", f.db.database.commits - before);
        check(grant.authority().playerEpoch == 2 && f.scope.equals(grant.authority().scope)
            && !f.main.writable() && f.special.writable() && f.main.normalFences == 0 && f.special.promotions == 1
            && ZonePreparedHandoff.hash(f.special.state).equals(seal.snapshotHash()), "promote the exact prepared snapshot once");
        check(!f.handoff.route("main", 1, 11) && !f.handoff.route(f.scope, 2, 10)
            && f.handoff.route(f.scope, 2, 11) && !f.handoff.route(f.scope, 2, 11), "one new sequence at the new owner");
        f.handoff.acknowledge(f.scope, 2, 11);
        var arrival = f.cross(f.ticket(false, 2), 12);
        check(arrival.authority().playerEpoch == 3 && f.main.writable() && !f.special.writable(), "same single writer on return");
    }

    private static void inputContinuity() {
        var cursor = new ZoneHandoffControl.InputCursor();
        long w = 1L, attack = 1L << 7;
        cursor.arm(4, 30);
        var held = new InputState(4, 31, w | attack, 2, 1, 0);
        var leftPress = new InputEdge(4, 31, 7, InputEdge.Action.PRESS);
        check(cursor.accepts(held) && cursor.accepts(leftPress, 31), "old owner initially applies the real press");
        cursor.applied(leftPress, 31);
        cursor.applied(held);
        cursor.arm(5, 31);
        var restoredHold = new InputState(5, 32, held.heldMask, 0, 0, 0);
        check(cursor.accepts(restoredHold) && restoredHold.heldMask == (w | attack)
            && !cursor.accepts(leftPress, 32) && !cursor.accepts(new InputEdge(5, 31, 7, InputEdge.Action.PRESS), 32),
            "restore W and mining without a second left click");
        cursor.applied(restoredHold);
        var release = new InputEdge(5, 33, 7, InputEdge.Action.RELEASE);
        check(!cursor.accepts(release, 32) && cursor.accepts(release, 34), "late release must wait for its held-state watermark");
        cursor.applied(release, 34);
        var released = new InputState(5, 34, w, 3, -2, 0);
        check(cursor.accepts(released) && (released.heldMask & attack) == 0 && !cursor.accepts(release, 34),
            "late release clears attack once and preserves physical W");
        cursor.applied(released);
        check(!cursor.accepts(restoredHold) && !cursor.accepts(new InputState(4, 35, attack, 0, 0, 0))
            && !cursor.accepts(new InputEdge(5, 36, 7, InputEdge.Action.PRESS), 35),
            "reject stale epochs, repeated snapshots and edges newer than captured state");
    }


    private static void authenticatedControl() throws Exception {
        int port;
        try (var reserve = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { port = reserve.getLocalPort(); }
        String saved = System.getProperty("nexus.hubPort");
        System.setProperty("nexus.hubPort", Integer.toString(port));
        String session = UUID.randomUUID().toString();
        byte[] proof = LoopbackHub.secret();
        var instance = new LoopbackHub.Instance("B", "1.18.2", "Fixture", LoopbackHub.Status.MENU);
        var response = new CompletableFuture<ZoneHandoffControl.Message>();
        try (var hub = new LoopbackHub("1.20.1", session, (lease, op, data, id) -> { throw new AssertionError("Control used RPC"); })) {
            hub.handoff((lease, process, link) -> event -> link.send(
                new ZoneHandoffControl.Message(ZoneHandoffControl.Type.REPLY, event.crossing(), event.request(), event.body())));
            LoopbackHub.discover(instance, proof);
            hub.approve(instance.id(), object("preparedHandoff", ZoneProtocol.PREPARED_HANDOFF));
            var lease = LoopbackHub.discover(instance, proof);
            try {
                LoopbackHub.openHandoff(new LoopbackHub.Lease("B", session, LoopbackHub.secret(), lease.settings()));
                throw new AssertionError("unapproved control token was accepted");
            } catch (IOException expected) {}
            try (var link = LoopbackHub.openHandoff(lease).link()) {
                link.start(response::complete);
                UUID crossing = UUID.randomUUID(), request = UUID.randomUUID();
                check(link.send(new ZoneHandoffControl.Message(ZoneHandoffControl.Type.COMMAND, crossing, request, object("probe", true))),
                    "authenticated persistent control queue");
                var reply = response.get(2, TimeUnit.SECONDS);
                check(reply.crossing().equals(crossing) && reply.request().equals(request) && flag(reply.body(), "probe"),
                    "crossing reply stays on the independent connection");
            }
        } finally {
            if (saved == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", saved);
        }
    }

    private static void benchmark(Fixture f) throws Exception {
        int warmup = 24, samples = 240;
        long[] elapsed = new long[samples], queue = new long[samples];
        long[] validate = new long[samples], commit = new long[samples];
        var running = new AtomicBoolean(true);
        var started = new CountDownLatch(1);
        var transactions = new AtomicInteger();
        var background = Executors.newSingleThreadExecutor();
        byte[] bulkPayload = "world-data-".repeat(1536).getBytes(StandardCharsets.US_ASCII);
        var load = background.submit(() -> {
            try (var writer = WorldStore.connect(f.root, f.lanes)) {
                while (running.get()) {
                    writer.transaction(true, true, () -> writer.update("INSERT OR REPLACE INTO idempotency_log VALUES (?,?,?,?)",
                        "benchmark-bulk", "benchmark", bulkPayload, bulkPayload));
                    transactions.incrementAndGet();
                    started.countDown();
                    Thread.sleep(4);
                }
            }
            return null;
        });
        try {
            check(started.await(5, TimeUnit.SECONDS), "background writer did not start");
            for (int i = 0; i < warmup + samples; i++) {
                var ticket = f.ticket((i & 1) == 0, i + 1);
                var sealed = f.seal(ticket, 2L * i + 1);
                var prepared = new ZonePreparedHandoff.TargetPrepared(ticket, sealed.finalInputSeq(), sealed.snapshotHash(), i + 1);
                long bothReady = System.nanoTime();
                var receipt = f.commit(sealed, prepared);
                var stats = f.db.commitTiming();
                check(stats != null && stats.committedAt() >= bothReady && receipt.matches(prepared), "real in-memory commit phase timings");
                if (i >= warmup) {
                    int index = i - warmup;
                    elapsed[index] = stats.committedAt() - bothReady;
                    queue[index] = stats.acquiredAt() - stats.queuedAt();
                    validate[index] = stats.validatedAt() - stats.acquiredAt();
                    commit[index] = stats.committedAt() - stats.validatedAt();
                }
                f.call("zonePlayerStep", f.host("playerUuid", f.player.toString(), "step", "resume", "crossingId",
                    ticket.crossing().toString(), "playerEpoch", receipt.newEpoch(), "targetScopeEpoch", ticket.target().scopeEpoch(),
                    "inputSeq", sealed.finalInputSeq() + 1));
            }
        } finally {
            running.set(false);
            background.shutdown();
            load.get(5, TimeUnit.SECONDS);
        }
        System.out.printf(Locale.ROOT, "PREPARED_CAS samples=%d warmup=%d bulk=%d snapshotBytes=%d profile=IN_MEMORY%n",
            samples, warmup, transactions.get(), WorldJson.encode(f.state).length);
        distribution("both-ready-to-commit", elapsed);
        distribution("queue", queue);
        distribution("validation", validate);
        distribution("commit", commit);
    }

    private static void distribution(String stage, long[] nanos) {
        Arrays.sort(nanos);
        System.out.printf(Locale.ROOT, "PREPARED_CAS %s ms P50=%.3f P95=%.3f P99=%.3f max=%.3f%n", stage,
            percentile(nanos, 50), percentile(nanos, 95), percentile(nanos, 99), percentile(nanos, 100));
    }

    private static void observerClock(Fixture f) throws Exception {
        int crossings = 24;
        long[] durations = new long[crossings];
        var timing = new Semaphore(0);
        var running = new AtomicBoolean(true);
        var commits = new AtomicInteger();
        var mirrors = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(2);
        var key = new ChunkKey(0, 0);
        var store = new ChunkStore(f.root, f.world.toString(), WorldStore.OVERWORLD, 0, 1, f.scope, "B");
        long initial = store.read(key).revision;
        var dirty = workers.submit(() -> {
            long[] revision = {initial};
            int pulses = 0;
            try (var writes = new ChunkWriteQueue(store, store.lease(), 4, (column, next, chunk) -> {
                revision[0] = next;
                commits.incrementAndGet();
            })) {
                ChunkWriteQueue.Capture capture = column -> observerColumn((commits.get() & 1) == 0);
                while (running.get()) {
                    writes.mark(key, revision[0]);
                    writes.tick(capture, 1, TimeUnit.MILLISECONDS.toNanos(1));
                    timing.release();
                    pulses++;
                    Thread.sleep(50);
                }
                writes.flush(capture, 5000);
            }
            return pulses;
        });
        var mirror = workers.submit(() -> {
            long revision = initial;
            while (running.get()) {
                var change = store.revisionChanges(Map.of(key, revision)).get(key);
                if (change.revision > revision) {
                    revision = store.read(key).revision;
                    mirrors.incrementAndGet();
                }
                Thread.sleep(5);
            }
            return null;
        });
        try {
            for (int i = 0; i < crossings; i++) {
                check(timing.tryAcquire(2, TimeUnit.SECONDS), "20 Hz observer clock stopped during handoff");
                boolean fromMain = (i & 1) == 0;
                var source = fromMain ? f.a : f.b;
                var target = fromMain ? f.b : f.a;
                long input = i * 2L + 1;
                long started = System.nanoTime();
                var grant = f.handoff.cross(f.endpoint(source), f.endpoint(target), UUID.randomUUID(), input, fromMain ? f.safe : null);
                f.handoff.acknowledgeNativeInput(target.scope(), grant.authority().playerEpoch, input + 1);
                durations[i] = System.nanoTime() - started;
                var authority = f.handoff.authority();
                check(authority.phase == ZoneProtocol.Phase.READY && authority.scope.equals(target.scope())
                    && authority.playerEpoch == i + 2L && authority.lastInputSeq == input + 1
                    && f.main.writable() != f.special.writable(), "20 Hz clock must retain exactly one native player and complete the input ACK");
            }
        } finally {
            running.set(false);
            workers.shutdown();
            check(dirty.get(6, TimeUnit.SECONDS) >= crossings, "dirty tracking must overlap every crossing");
            mirror.get(6, TimeUnit.SECONDS);
        }
        Arrays.sort(durations);
        check(commits.get() >= crossings / 2 && mirrors.get() > 1, "terrain must keep draining while players cross");
        check(percentile(durations, 95) < 500 && percentile(durations, 100) < 1000, "redstone handoff exceeds latency budget");
        System.out.printf(Locale.ROOT,
            "OBSERVER_CLOCK 20Hz coldCrossings=%d commits=%d mirrorRefreshes=%d P50=%.3fms P95=%.3fms max=%.3fms%n",
            crossings, commits.get(), mirrors.get(), percentile(durations, 50), percentile(durations, 95), percentile(durations, 100));
    }

    private static ChunkSnapshot observerColumn(boolean powered) {
        var snapshot = object("dimension", WorldStore.OVERWORLD, "chunkX", 0, "chunkZ", 0, "sourceInstance", "B",
            "version", "1.18.2", "y0", 0, "sizeY", 16,
            "palette", array("minecraft:stone", "minecraft:observer[facing=east,powered=" + powered + "]",
                "minecraft:observer[facing=west,powered=" + powered + "]"), "runs", array(1, 1, 2, 1, 0, 4094),
            "biomes", object("palette", array("minecraft:plains"), "runs", array(0, 1024)));
        return new Gson().fromJson(snapshot, ChunkSnapshot.class);
    }

    private static double percentile(long[] sorted, int percentile) {
        return sorted[(int)Math.ceil(sorted.length * percentile / 100.0) - 1] / 1_000_000.0;
    }

    static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory("nexus-prepared-");
        final UUID world = UUID.randomUUID(), session = UUID.randomUUID(), player = UUID.randomUUID(), zone = UUID.randomUUID();
        final String scope = ZoneProtocol.scope(zone);
        final WorldWriteLanes lanes = new WorldWriteLanes();
        final JournalTables db;
        final WorldService service;
        final ZonePlayerHandoff handoff;
        final Resident main = new Resident(true), special = new Resident(false);
        final ZonePreparedHandoff.Side a, b;
        final JsonObject state, safe;

        Fixture() throws IOException {
            WorldStore.initialize(root, world.toString());
            db = WorldStore.connect(root, lanes);
            call("transfer", object("owner", "A", "expected", 0));
            var writer = object("owner", "A", "epoch", 1);
            var chunk = object("dimension", WorldStore.OVERWORLD, "chunkX", 0, "chunkZ", 0, "sourceInstance", "A",
                "version", "1.20.1", "y0", 0, "palette", array("minecraft:stone"), "runs", array(0, 4096),
                "biomes", object("palette", array("minecraft:plains"), "runs", array(0, 1024)));
            writer.add("chunk", chunk);
            String stage = call("stage", writer).getAsString();
            long revision = call("commit", object("owner", "A", "epoch", 1,
                "writes", array(object("stage", stage, "expected", 0)))).getAsLong();
            call("zoneCreate", host("zoneId", zone.toString(), "targetInstanceId", "B", "targetVersion", "1.18.2",
                "profileFingerprint", "fixture", "chunkX", 0, "chunkZ", 0));
            call("zoneActivate", host("zoneId", zone.toString(), "scopeEpoch", 1, "expectedRevision", revision, "profileFingerprint", "fixture"));
            call("zoneArmActivation", host("zoneId", zone.toString(), "scopeEpoch", 2, "expectedRevision", revision, "profileFingerprint", "fixture"));
            a = new ZonePreparedHandoff.Side("A", UUID.randomUUID(), "main", 2);
            b = new ZonePreparedHandoff.Side("B", UUID.randomUUID(), scope, 2);
            state = object("playerUuid", player.toString(), "dimension", WorldStore.OVERWORLD, "x", 8, "y", 64, "z", 8,
                "player", "health-and-pose".repeat(128), "inventory", "inventory-item".repeat(450));
            safe = object("dimension", WorldStore.OVERWORLD, "x", -1, "y", 64, "z", 8);
            main.other = special;
            special.other = main;
            main.state = state.deepCopy();
            service = WorldService.open(root, world.toString());
            handoff = new ZonePlayerHandoff(service, player, "A", 1);
            handoff.start(endpoint(a), state, safe);
            db.checkpoint(); // The last completed native save before a crossing.
        }

        com.google.gson.JsonElement call(String op, JsonObject args) {
            return WorldStore.operate(db, op, args, UUID.randomUUID().toString(), null);
        }

        JsonObject host(Object... fields) {
            var args = object(fields);
            args.addProperty("zoneProtocol", ZoneProtocol.VERSION);
            args.addProperty("owner", "A");
            args.addProperty("epoch", 1);
            return args;
        }

        ZonePreparedHandoff.Ticket ticket(boolean fromMain, long epoch) {
            return new ZonePreparedHandoff.Ticket(session, UUID.randomUUID(), player, epoch, 7, fromMain ? a : b,
                fromMain ? b : a, ZonePreparedHandoff.hash(state));
        }

        ZonePreparedHandoff.SourceSealed seal(ZonePreparedHandoff.Ticket ticket, long cut) {
            // The sealed state differs from the last saved state so restart verification checks actual recovery data.
            var finalState = state.deepCopy();
            finalState.addProperty("finalMarker", cut);
            return new ZonePreparedHandoff.SourceSealed(ticket, cut, ZonePreparedHandoff.hash(finalState), finalState);
        }

        ZonePreparedHandoff.Receipt commit(ZonePreparedHandoff.SourceSealed seal, ZonePreparedHandoff.TargetPrepared prepared) {
            var args = host("playerUuid", player.toString(), "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF,
                "seal", seal.json(), "prepared", prepared.json(), "safePosition", safe);
            return ZonePreparedHandoff.Receipt.read(WorldStore.operate(db, ZonePreparedHandoff.COMMIT,
                args, seal.ticket().crossing().toString(), null).getAsJsonObject());
        }

        ZonePlayerHandoff.Endpoint endpoint(ZonePreparedHandoff.Side side) {
            return new ZonePlayerHandoff.Endpoint(side.scope(), side.scopeEpoch(), side.equals(a) ? main : special);
        }

        ZonePlayerHandoff.Grant cross(ZonePreparedHandoff.Ticket ticket, long cut) throws Exception {
            return handoff.crossPrepared(endpoint(ticket.source()), endpoint(ticket.target()), ticket, cut,
                ticket.source().equals(a) ? safe : null, receipt -> {});
        }

        JsonObject status() { return call("zonePlayerStatus", host("playerUuid", player.toString())).getAsJsonObject(); }

        @Override public void close() throws Exception {
            WorldService.release(root);
            db.close();
            TestFiles.deleteTree(root);
        }

        final class Resident implements ZonePlayerHandoff.PreparedPlayer {
            Resident other;
            JsonObject state, staged;
            UUID applied;
            boolean active, held, failFence, failPromote;
            int normalFences, promotions;

            Resident(boolean active) { this.active = active; }
            boolean writable() { return active && !held; }

            @Override public ZonePreparedHandoff.SourceSealed seal(ZonePreparedHandoff.Ticket ticket, long cut) throws IOException {
                if (failFence) throw new IOException("canceled before source seal");
                check(writable() && !other.writable(), "only old authority may seal");
                held = true;
                return Fixture.this.seal(ticket, cut);
            }

            @Override public ZonePreparedHandoff.TargetPrepared validate(ZonePreparedHandoff.SourceSealed seal) {
                check(!writable() && !other.writable(), "both endpoints must be fenced before commit");
                staged = seal.snapshot();
                return new ZonePreparedHandoff.TargetPrepared(seal.ticket(), seal.finalInputSeq(), seal.snapshotHash(), 1);
            }

            @Override public CompletableFuture<Void> demotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) {
                check(held && receipt.matches(ticket), "only a committed receipt demotes the sealed source");
                active = false;
                return CompletableFuture.completedFuture(null);
            }

            @Override public void promotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) throws IOException {
                check(receipt.matches(ticket) && ZonePreparedHandoff.hash(staged).equals(receipt.snapshotHash()), "target must use prepared data");
                promote(ticket.crossing(), receipt.newEpoch(), staged);
            }

            @Override public JsonObject fence(UUID crossing, long cut) throws IOException {
                normalFences++;
                if (failFence) throw new IOException("native fence canceled");
                held = true;
                return state.deepCopy();
            }
            @Override public void prepare(UUID crossing, JsonObject snapshot) { staged = snapshot.deepCopy(); }
            @Override public void demote(UUID crossing) { active = false; }
            @Override public void promote(UUID crossing, long epoch, JsonObject snapshot) throws IOException {
                if (crossing.equals(applied)) return;
                check(!other.writable(), "cannot promote while old owner can still act");
                if (failPromote) {
                    failPromote = false;
                    throw new IOException("injected target application failure");
                }
                state = snapshot.deepCopy();
                active = true;
                held = false;
                applied = crossing;
                promotions++;
            }

            @Override public void cancelPreparation(UUID crossing) { staged = null; }
            @Override public void resumeFencedSource(UUID crossing, long epoch) {
                check(!other.writable(), "rollback cannot bring back an old writer after a commit");
                active = true;
                held = false;
            }
        }
    }
}
