package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.ZoneArrival;
import com.nobodiiiii.nexus.runtime.ZonePlayerHandoff;
import com.nobodiiiii.nexus.runtime.ZonePreparedHandoff;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

public final class BlockBoxArrivalTest {
    public static void main(String[] args) throws Exception {
        for (boolean focused : new boolean[]{true, false}) {
            for (boolean hot : new boolean[]{false, true}) exercise(hot, focused);
        }
        System.out.println("PASS 方块盒快慢交接、前台回退、延迟释放及丢失回执重试");
    }

    private static void exercise(boolean hot, boolean focused) throws Exception {
        var root = Files.createTempDirectory("nexus-box-arrival-");
        var zone = UUID.randomUUID();
        var session = UUID.randomUUID();
        var player = UUID.randomUUID();
        var id = UUID.randomUUID();
        var box = new BlockBoxManifest(zone, ZoneBounds.blockBox(0, 63, 0, 1, 65, 1), "host", "guest",
            "1.18.2", BlockBoxManifest.State.ACTIVE, 4, 1);
        var store = new BlockBoxPlayerStore(root, box, player, session);
        var from = objectOf("dimension", "minecraft:overworld", "x", -0.25, "y", 64, "z", 0.5);
        var state = from.deepCopy();
        state.addProperty("playerUuid", player.toString());
        var safe = from.deepCopy();
        safe.addProperty("x", -4.5);
        state.add("zoneSafeMainPosition", safe);
        var source = new Resident(store, state);
        var target = new Resident(store, state);
        var main = new ZonePlayerHandoff.Endpoint("main", 1, source);
        var peer = new ZonePlayerHandoff.Endpoint(ZoneProtocol.scope(zone), 1, target);
        int[] decisions = {0}, resumes = {0};
        var driver = new ZonePlayerHandoff(new ZonePlayerHandoff.Journal() {
            @Override public boolean exclusiveNativeLease() { return store.exclusiveNativeLease(); }
            @Override public com.google.gson.JsonElement call(String op, JsonObject args, UUID request) throws IOException {
                var result = store.call(op, args, request);
                if (op.equals(ZonePreparedHandoff.COMMIT))
                    check(store.call(op, args, request).equals(result), "prepared receipt replay");
                if (args.has("step") && args.get("step").getAsString().equals("resume") && ++resumes[0] == 1)
                    throw new IOException("lost input acknowledgement");
                if (args.has("step") && (args.get("step").getAsString().equals("returnUnfocused")
                    || args.get("step").getAsString().equals("finishArrival")) && ++decisions[0] == 1)
                    throw new IOException("lost journal response");
                return result;
            }
        }, player, "host", 1);
        try {
            box.save(root);
            source.acquire();
            driver.start(main, state, from);
            if (hot) {
                var ticket = new ZonePreparedHandoff.Ticket(session, id, player, 1, 4,
                    new ZonePreparedHandoff.Side("host", UUID.randomUUID(), main.scope(), 1),
                    new ZonePreparedHandoff.Side("guest", UUID.randomUUID(), peer.scope(), 1), ZonePreparedHandoff.hash(state));
                for (var stale : new ZonePreparedHandoff.Ticket[]{
                    new ZonePreparedHandoff.Ticket(UUID.randomUUID(), UUID.randomUUID(), player, 1, 4,
                        ticket.source(), ticket.target(), ticket.warmHash()),
                    new ZonePreparedHandoff.Ticket(session, UUID.randomUUID(), player, 1, 3,
                        ticket.source(), ticket.target(), ticket.warmHash())}) {
                    try {
                        driver.crossPrepared(main, peer, stale, 1, null, ignored -> {});
                        throw new AssertionError("stale session or boundary admitted");
                    } catch (IOException expected) {
                        check(source.lease != null && target.lease == null && driver.authority().phase == ZoneProtocol.Phase.READY
                            && store.read().get("playerEpoch").getAsLong() == 1, "reject without transferring authority");
                    }
                }
                target.failPromotions = focused ? 2 : 0;
                try {
                    driver.crossPrepared(main, peer, ticket, 1, null, ignored -> {});
                    check(!focused && target.prepared, "prepared crossing used");
                } catch (IOException failed) {
                    check(focused && driver.authority() == null, "promotion interruption");
                    try { driver.retryInterrupted(); throw new AssertionError("missing recovery interruption"); }
                    catch (IOException lost) {
                        var persisted = store.read();
                        check(persisted.has("preparedReceipt") && persisted.get("phase").getAsString().equals("RECOVERING"),
                            "proof survives recovery");
                    }
                    driver.retryInterrupted();
                    check(driver.authority().phase == ZoneProtocol.Phase.RECOVERING, "second recovery");
                }
                check(source.prepared, "prepared source demoted");
            } else driver.cross(main, peer, id, 1, null);
            check(safe.equals(store.read().get("lastSafeMainPosition")), "landing captured with source fence");
            check(source.lease == null && target.lease != null, "only destination has native lock");
            var arrival = new ZoneArrival(id, 2, main.scope(), peer.scope(), from);
            class Delivery implements ZoneArrival.Delivery {
                int publishes, releases, attempts;
                @Override public void publish(ZoneProtocol.PlayerAuthority authority) {
                    check(authority.playerEpoch == (focused ? 2 : 3) && authority.phase == ZoneProtocol.Phase.READY, "epoch");
                    publishes++;
                }
                @Override public void release(String scope, UUID crossing, long epoch) throws Exception {
                    check(!focused && scope.equals(peer.scope()) && crossing.equals(id) && epoch == 2, "revoke old grant");
                    if (++releases == 1) throw new IOException("delayed release");
                    target.demote(id);
                }
                @Override public void apply(String scope, UUID crossing, long epoch, boolean focus) throws Exception {
                    check(focus == focused && scope.equals(focused ? peer.scope() : main.scope()), "decision frozen");
                    if (!focused) source.acquire();
                    if (++attempts == 1) throw new IOException("lost native response");
                }
            }
            var delivery = new Delivery();
            int failures = 0;
            for (int i = 0; i < 6; i++) {
                try { check(arrival.complete(driver, i == 0 ? focused : !focused, delivery), "completion"); }
                catch (IOException injected) { failures++; }
            }
            check(failures == (focused ? 2 : 3) && decisions[0] == 1 && delivery.publishes == 1
                && delivery.attempts == 2 && delivery.releases == (focused ? 0 : 2), "retry only incomplete stage");
            check((source.lease == null) == focused && (target.lease != null) == focused, "native owner");
            check(store.read().get("playerEpoch").getAsLong() == (focused ? 2 : 3), "no duplicate transition");
            check(!store.read().has("preparedReceipt"), "completed proof retired");
            check(!new ZoneArrival(id, 2, main.scope(), peer.scope(), from).complete(driver, focused, delivery), "late timeout");
            if (focused) {
                var evacuation = UUID.randomUUID();
                var home = ZoneArrival.evacuation(evacuation, 3, peer.scope());
                driver.cross(peer, main, evacuation, 2, null);
                check(home.complete(driver, false, new ZoneArrival.Delivery() {
                    public void publish(ZoneProtocol.PlayerAuthority grant) { check(grant.scope.equals("main"), "evacuation scope"); }
                    public void release(String scope, UUID crossing, long epoch) { throw new AssertionError("evacuation rolled back"); }
                    public void apply(String scope, UUID crossing, long epoch, boolean settled) {
                        check(settled && epoch == 3 && evacuation.equals(crossing), "administrative landing");
                    }
                }), "evacuation complete");
                driver.cross(main, peer, UUID.randomUUID(), 3, from);
                try { driver.acknowledgeNativeInput(peer.scope(), 4, 4); throw new AssertionError("ack reply lost"); }
                catch (IOException lost) { check(store.read().get("lastInputSeq").getAsLong() == 4, "durable input"); }
                driver.acknowledgeNativeInput(peer.scope(), 4, 4);
                check(driver.authority().phase == ZoneProtocol.Phase.READY && driver.authority().lastInputSeq == 4, "ack replay");
            }
        } finally {
            source.demote(id);
            target.demote(id);
            TestFiles.deleteTree(root);
        }
    }

    private static final class Resident implements ZonePlayerHandoff.PreparedPlayer {
        final BlockBoxPlayerStore store;
        final JsonObject snapshot;
        FileChannel lease;
        boolean prepared;
        int failPromotions;
        Resident(BlockBoxPlayerStore store, JsonObject snapshot) { this.store = store; this.snapshot = snapshot; }
        void acquire() throws IOException { if (lease == null) lease = store.claimNative(); }
        @Override public JsonObject fence(UUID id, long seq) { return snapshot.deepCopy(); }
        @Override public void prepare(UUID id, JsonObject state) { check(lease == null, "observer"); }
        @Override public void demote(UUID id) throws IOException { if (lease != null) lease.close(); lease = null; }
        @Override public void promote(UUID id, long epoch, JsonObject state) throws IOException {
            if (failPromotions > 0) {
                failPromotions--;
                throw new IOException("promotion interrupted");
            }
            acquire();
        }
        @Override public void cancelPreparation(UUID id) {}
        @Override public void resumeFencedSource(UUID id, long epoch) throws IOException { acquire(); }
        @Override public ZonePreparedHandoff.SourceSealed seal(ZonePreparedHandoff.Ticket ticket, long seq) {
            return new ZonePreparedHandoff.SourceSealed(ticket, seq, ZonePreparedHandoff.hash(snapshot), snapshot);
        }
        @Override public ZonePreparedHandoff.TargetPrepared validate(ZonePreparedHandoff.SourceSealed seal) {
            return new ZonePreparedHandoff.TargetPrepared(seal.ticket(), seal.finalInputSeq(), seal.snapshotHash(), 1);
        }
        @Override public CompletableFuture<Void> demotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) {
            return CompletableFuture.runAsync(() -> {
                try {
                    check(receipt.json().equals(store.read().get("preparedReceipt")), "demotion proof");
                    Thread.sleep(15);
                    demote(ticket.crossing());
                    prepared = true;
                }
                catch (Exception e) { throw new AssertionError(e); }
            });
        }
        @Override public void promotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) throws IOException {
            promote(ticket.crossing(), receipt.newEpoch(), snapshot);
            prepared = true;
        }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
