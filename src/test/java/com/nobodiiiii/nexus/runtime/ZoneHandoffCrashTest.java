package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.ZonePreparedHandoffTest.check;

public final class ZoneHandoffCrashTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            inspect(Path.of(args[0]), args[1], args[2], args[3], args[4]);
            return;
        }
        beforeSeal();
        sealedWithoutCommit();
        interruptedAppend();
        rejectedCommit();
        lostReceipt();
        failedPromotion();
        corruptCompleteRecord();
        foregroundHandoff();
        System.out.println("PASS prepared handoff failure, lost receipt, deferred save, partial write retry, CRC and reopen");
    }

    private static void foregroundHandoff() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            var entering = f.ticket(true, 1);
            var first = f.cross(entering, 4);
            var admitted = f.handoff.resolvePresentation(entering.crossing(), first.authority().playerEpoch, true,
                ZoneProtocol.MAIN, null);
            check(admitted.authority().phase == ZoneProtocol.Phase.READY && admitted.authority().scope.equals(f.scope)
                && admitted.authority().lastInputSeq == 4, "focused destination can settle with no fabricated input");
            var leaving = f.ticket(false, admitted.authority().playerEpoch);
            var second = f.cross(leaving, 6);
            var from = object("dimension", WorldStore.OVERWORLD, "x", -4, "y", 64, "z", 8);
            var returned = f.handoff.resolvePresentation(leaving.crossing(), second.authority().playerEpoch, false, f.scope, from);
            check(returned.authority().phase == ZoneProtocol.Phase.READY && returned.authority().scope.equals(f.scope)
                && returned.authority().playerEpoch == second.authority().playerEpoch + 1
                && returned.snapshot().get("x").getAsDouble() == -4
                && !f.handoff.route(ZoneProtocol.MAIN, second.authority().playerEpoch, 7)
                && f.handoff.route(f.scope, returned.authority().playerEpoch, 7),
                "NGB_PENDING returns authority to the original side and fences every delayed input");
            check(f.handoff.resolvePresentation(leaving.crossing(), second.authority().playerEpoch, true, f.scope, from) == null,
                "a late window acknowledgement cannot reclaim writing rights");
        }
        System.out.println("PASS focused and NGB_PENDING Windows outcomes settle without waiting for another input");
    }

    private static void beforeSeal() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            long commits = f.db.database.commits;
            f.main.failFence = true;
            expectFailure(() -> f.cross(f.ticket(true, 1), 1));
            check(f.main.writable() && !f.special.writable() && f.db.database.commits == commits,
                "cancellation before sealing leaves the old writer and performs no commit");
            restart(f, "main", ZonePreparedHandoff.hash(f.state));
        }
    }

    private static void sealedWithoutCommit() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            var ticket = f.ticket(true, 1);
            var seal = f.main.seal(ticket, 5);
            f.special.validate(seal);
            check(!f.main.writable() && !f.special.writable(), "source and target are fenced before CAS");
            restart(f, "main", ZonePreparedHandoff.hash(f.state));
            check(string(f.status(), "phase").equals("READY") && number(f.status(), "playerEpoch") == 1, "no volatile proof grants target authority");
            f.main.resumeFencedSource(ticket.crossing(), 1);
            f.special.cancelPreparation(ticket.crossing());
            check(f.main.writable() && !f.special.writable(), "reopening a pre-commit cut authorizes only the old source");
        }
    }

    private static void interruptedAppend() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            var ticket = f.ticket(true, 1);
            var seal = f.seal(ticket, 7);
            f.cross(ticket, 7);
            inject(f, JournalTables.FaultPoint.HALF_APPEND);
            try { f.db.checkpoint(); throw new AssertionError("short write was accepted"); }
            catch (UncheckedIOException expected) {}
            check(!f.main.writable() && f.special.writable() && !f.db.database.pending.isEmpty(),
                "failed save retains the in-memory authority and pending rows");
            restart(f, "main", ZonePreparedHandoff.hash(f.state));
            f.db.checkpoint();
            restart(f, f.scope, seal.snapshotHash());
        }
    }

    private static void rejectedCommit() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            inject(f, JournalTables.FaultPoint.BEFORE_COMMIT);
            expectFailure(() -> f.cross(f.ticket(true, 1), 8));
            check(f.main.writable() && !f.special.writable() && f.db.database.pending.isEmpty(),
                "rejection before commit releases only the old writer");
            restart(f, "main", ZonePreparedHandoff.hash(f.state));
        }
    }

    private static void lostReceipt() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            var ticket = f.ticket(true, 1);
            var seal = f.seal(ticket, 9);
            inject(f, JournalTables.FaultPoint.AFTER_COMMIT);
            expectFailure(() -> f.cross(ticket, 9));
            check(!f.main.writable() && !f.special.writable() && f.handoff.authority() == null,
                "a lost receipt must not release either route");
            long commits = f.db.database.commits;
            var proof = new ZonePreparedHandoff.TargetPrepared(ticket, 9, seal.snapshotHash(), 1);
            check(f.commit(seal, proof).matches(proof) && f.db.database.commits == commits,
                "receipt replay must issue no second commit or epoch");
            restart(f, "main", ZonePreparedHandoff.hash(f.state));
            f.db.checkpoint();
            restart(f, f.scope, seal.snapshotHash());
            f.handoff.retryInterrupted();
            f.handoff.retryInterrupted();
            check(!f.main.writable() && f.special.writable() && f.special.promotions == 1
                && !f.handoff.route("main", 1, 10) && ZonePreparedHandoff.hash(f.special.state).equals(seal.snapshotHash()),
                "recover the exact snapshot at the new owner once");
        }
    }

    private static void failedPromotion() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            var ticket = f.ticket(true, 1);
            f.special.failPromote = true;
            expectFailure(() -> f.cross(ticket, 11));
            String expected = f.seal(ticket, 11).snapshotHash();
            check(!f.main.writable() && !f.special.writable() && number(f.status(), "playerEpoch") == 2,
                "target application failure cannot undo a committed CAS");
            f.db.checkpoint();
            restart(f, f.scope, expected);
            f.handoff.retryInterrupted();
            check(f.special.writable() && !f.main.writable() && f.special.promotions == 1
                && ZonePreparedHandoff.hash(f.special.state).equals(expected), "retry promotion from journal state");
            check(!f.handoff.route(f.scope, 2, 11) && !f.handoff.route("main", 1, 12)
                && f.handoff.route(f.scope, 2, 12) && !f.handoff.route(f.scope, 2, 12),
                "recovery keeps the input cutoff and rejects old and repeated actions");
        }
    }

    private static void corruptCompleteRecord() throws Exception {
        try (var f = new ZonePreparedHandoffTest.Fixture()) {
            f.cross(f.ticket(true, 1), 4);
            f.db.checkpoint();
            try (var file = FileChannel.open(f.root.resolve(WorldStore.DATABASE), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                long last = file.size() - 1;
                ByteBuffer value = ByteBuffer.allocate(1);
                check(file.read(value, last) == 1, "expected a complete record for corruption");
                value.put(0, (byte)(value.get(0) ^ 0x20)).flip();
                check(file.write(value, last) == 1, "inject CRC corruption");
            }
            restart(f, "corrupt", "");
        }
    }

    private static void inject(ZonePreparedHandoffTest.Fixture f, JournalTables.FaultPoint point) {
        f.db.database.fault = at -> {
            if (at == point) {
                f.db.database.fault = null;
                throw new IOException("injected journal failure at " + point);
            }
        };
    }

    private static void restart(ZonePreparedHandoffTest.Fixture f, String target, String digest) throws Exception {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path java = Files.isRegularFile(bin.resolve("java.exe")) ? bin.resolve("java.exe") : bin.resolve("java");
        Process child = new ProcessBuilder(java.toString(), "-ea", "-cp", System.getProperty("java.class.path"),
            ZoneHandoffCrashTest.class.getName(), f.root.toString(), f.world.toString(), f.player.toString(), target, digest)
            .inheritIO().start();
        if (!child.waitFor(15, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            throw new AssertionError("restarted test JVM did not inspect the journal");
        }
        check(child.exitValue() == 0, "restarted JVM must recover the same saved owner and snapshot");
    }

    private static void inspect(Path root, String world, String player, String target, String digest) throws IOException {
        try (var authority = new WorldAuthority(root, world)) {
            check(!target.equals("corrupt"), "corrupt journal must remain unavailable");
            var stored = authority.call("zonePlayerStatus", object("zoneProtocol", ZoneProtocol.VERSION, "playerUuid", player),
                UUID.randomUUID().toString()).getAsJsonObject();
            check(target.equals(string(stored, "ownerScope"))
                && digest.equals(ZonePreparedHandoff.hash(stored.getAsJsonObject("state"))), "restart snapshot digest and owner");
        } catch (UncheckedIOException problem) {
            check(target.equals("corrupt") && problem.getCause().getMessage().contains("checksum"), "restart found the injected CRC failure");
        }
    }

    @FunctionalInterface private interface Action { void run() throws Exception; }

    private static void expectFailure(Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected an injected handoff failure");
        } catch (IOException expected) {}
    }
}
