package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.util.UUID;

/** Shared by both families of integrated servers. Only the native game decodes the returned stacks. */
class ZoneLoanSource<P> {
    final P player;
    final UUID id;
    final long epoch;
    final ZoneInventoryLoan loan;
    final Point origin;
    final JsonObject request;
    private final long offeredTick;
    private final long started = System.nanoTime();
    private long nextOffer, nextRead, nextCancel;
    private boolean cancelled;
    private ZoneInventoryLoan.Entry applied;
    boolean itemResumed;
    long revision;
    boolean nextHand;
    final ZoneInteractionFrame frame;

    // Check before picking/using a hand, and again before ending native item use.
    // Only a new offer is gated. Claims, returns and settlement must still drain.
    static boolean mayOffer(boolean current, boolean saving) {
        if (saving) {
            Count.BLOCK_LOAN_SAVING.hit();
            return false;
        }
        if (current && ZoneLocalSession.interactions()) return true;
        Count.BLOCK_USE_REFUSED.hit();
        ZoneHeldUse.diagnostic("lastUseRefusal","Offer no longer current");
        return false;
    }

    static boolean offer(ZoneInventoryLoan loan, ZoneInventoryLoan.Inventory inventory,
                         ZonePlayGate.Edge edge, int attackTicks) throws IOException {
        try {
            loan.offer(inventory,edge,attackTicks);
            return true;
        } catch (LiveMount.LoanSaving refused) {
            // A cut started after preflight. Keep both native inventories in place.
            Count.BLOCK_LOAN_SAVING.hit();
            return false;
        }
    }

    static void prepare(ZoneInventoryLoan loan, JsonObject request) {
        if ("use".equals(request.get("kind").getAsString())) {
            String session = com.nobodiiiii.nexus.bridge.AutoRuntime.activeSessionId();
            if (session.isEmpty()) throw new IllegalStateException("No native interaction session");
            loan.useActionSlot(UUID.fromString(session));
        }
    }

    // A result notification is a hint, never proof of inventory ownership.
    // The receiver still consumes the one matching receipt on its server thread.
    static void completed(UUID id, long epoch) {
        ZoneLocalSession.sendInteraction(id, AtomicFiles.objectOf("kind","actionResult","epoch",epoch));
    }

    boolean digging() {
        return request != null && request.has("attack") && request.get("attack").getAsBoolean()
            && !request.has("roamingId");
    }

    boolean nativeUse() { return request!=null && request.has("nativeUse"); }
    // Custody of the stacks does not transfer movement. Recovery and an explicit
    // inventory switch have no active gameplay input to admit.
    boolean mobile() { return request != null && !inventory(); }

    void releaseDig() {
        if (digging()) ZoneLocalSession.sendInteraction(id,
            AtomicFiles.objectOf("kind","hold","epoch",epoch,"down",false));
    }

    boolean matches(UUID action, long playerEpoch) { return id.equals(action) && epoch == playerEpoch; }

    ZoneLoanSource(P player, UUID id, long epoch, ZoneInventoryLoan loan, Point origin, JsonObject request) {
        this(player,id,epoch,loan,origin,request,-1);
    }

    ZoneLoanSource(P player, UUID id, long epoch, ZoneInventoryLoan loan, Point origin, JsonObject request, long offeredTick) {
        this(player, id, epoch, loan, origin, request, offeredTick, ZoneInteractionFrame.read(request));
    }

    ZoneLoanSource(P player, UUID id, long epoch, ZoneInventoryLoan loan, Point origin, JsonObject request,
                   long offeredTick, ZoneInteractionFrame frame) {
        this.frame = frame;
        this.offeredTick = offeredTick;
        this.player = player;
        this.id = id;
        this.epoch = epoch;
        this.loan = loan;
        this.origin = origin;
        this.request = request;
        revision=placement() ? request.getAsJsonObject("placement").get("revision").getAsLong()
            : request!=null && request.has("layout") ? request.get("layout").getAsLong() : -1;
    }

    /** The sender's attack clock is fenced while the stacks are lent. */
    int attackRecovery(ZoneInventoryLoan.Entry result, long tick) {
        if (!result.attackSpent() || request == null || !request.has("attack") || !request.get("attack").getAsBoolean()
            || offeredTick < 0) return -1;
        return (int)Math.min(ZoneInventoryLoan.MAX_ATTACK_TICKS, Math.max(0, tick-offeredTick));
    }

    void offer() {
        nextOffer = System.nanoTime() + 300_000_000L;
        nextRead = System.nanoTime() + 100_000_000L;
        ZoneLocalSession.sendInteraction(id, request);
    }

    boolean inventory() { return request != null && "inventory".equals(request.get("kind").getAsString()); }
    boolean pickup() { return request != null && "pickup".equals(request.get("kind").getAsString()); }
    boolean placement() { return request != null && request.has("placement"); }

    void cancel() {
        cancelled = true;
        long now = System.nanoTime();
        if (nextCancel != 0 && now - nextCancel < 0) return;
        if (ZoneLocalSession.sendInteraction(id, AtomicFiles.objectOf("kind", "cancel", "epoch", epoch)))
            nextCancel = now + 100_000_000L;
    }

    private boolean outOfRange(Point eye) {
        // Held use and mining re-clip their live rays on the owner. Inventory
        // and pickup have no interaction ray. For a single click use the
        // sending server's reach in the same frame as the original eye.
        if (nativeUse() || digging() || inventory() || pickup()) return false;
        return eye.distance(origin) > request.get(request.has("roamingId") ? "entityReach" : "blockReach").getAsDouble();
    }

    ZoneInventoryLoan.Entry poll(boolean current, Point eye, boolean notified) throws IOException {
        if (applied != null) return applied;
        boolean expired = request == null || !current || !ZoneLocalSession.handoffAvailable() || outOfRange(eye);
        if (expired) cancelled = true;
        long now = System.nanoTime();
        if (!notified && !expired && !pickup() && now < nextRead) return null;
        nextRead = now + 100_000_000L;
        var entry = loan.read();
        if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.OFFERED) {
            if (expired || now - started > 1_500_000_000L) {
                entry = loan.cancel();
                if (entry != null && request != null)
                    (expired ? Count.BLOCK_LOAN_EXPIRED : Count.BLOCK_LOAN_TIMEOUT).hit();
            } else if (now >= nextOffer) offer();
        }
        if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.INVENTORY && expired) {
            var recovered = loan.recoverInventory();
            if (recovered != null) entry = recovered;
        }
        if (entry != null && entry.phase() == ZoneInventoryLoan.Phase.RETURNED) {
            if (request != null && !pickup() && !inventory() && entry.menu() == 0)
                ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INVENTORY_RETURNED, id, epoch,
                    placement() ? "Place" : request.has("attack") && request.get("attack").getAsBoolean() ? "Attack" : "Use", started);
            return entry;
        }
        if (expired) {
            ZoneLocalSession.platform().bridge().diagnostics.put("zoneInventoryLoan", "AWAITING_RECEIPT");
            cancel();
        }
        return null;
    }

    boolean applied() { return applied != null; }

    // Keep the actual receipt until the slot release has been confirmed. A
    // missing answer must not reload the inventory or re-run an item action.
    void settle(ZoneInventoryLoan.Entry entry) throws IOException {
        applied = entry;
        loan.settled();
    }

    boolean canResumeItem(ZoneInventoryLoan.Entry entry) {
        return Features.ITEM_RESUME && !cancelled && !itemResumed && request!=null && entry.resumeItem()
            && entry.edge().equals(com.nobodiiiii.nexus.zone.ZoneUse.edge(request))
            && entry.continuation().hit().revision()==revision;
    }

    /** Only a committed capture can renew a held loan. Release refreshes the
     * manifest before removing its cell fences. Never trust a wire revision. */
    interface Release { void release(UUID id) throws IOException; }
    boolean refreshLayout(UUID action,long stamp,JsonObject data,Release cells,
                          java.util.function.LongSupplier actual) throws IOException {
        if (!matches(action,stamp) || !nativeUse() || !placement() || cancelled
                || data.get("base").getAsLong()!=revision) return false;
        cells.release(id);
        frame.reserving=false;
        long applied=actual.getAsLong();
        if (applied!=data.get("revision").getAsLong() || applied<=revision) {
            cancel();
            return false;
        }
        revision=applied;
        ZoneHeldUse.refreshed(id,data.get("repeatId").getAsLong());
        return true;
    }

    static final class Settlement {
        final UUID id;
        final long epoch;
        final int menu;
        private long next;

        Settlement(UUID id, long epoch, int menu) { this.id = id; this.epoch = epoch; this.menu = menu; }

        void announce() {
            if (System.nanoTime() >= next && ZoneLocalSession.sendPeer(ZoneHandoffControl.Type.CROSS_RETURNED, id,
                AtomicFiles.objectOf("epoch", epoch, "menu", menu))) next = System.nanoTime() + 200_000_000L;
        }

        boolean matches(UUID other, long stamp, int window) { return id.equals(other) && epoch == stamp && menu == window; }
        static void ack(UUID id, long epoch, int menu) {
            ZoneLocalSession.sendPeer(ZoneHandoffControl.Type.CROSS_RETURNED, id,
                AtomicFiles.objectOf("epoch", epoch, "menu", menu, "ack", true));
        }
    }
}
