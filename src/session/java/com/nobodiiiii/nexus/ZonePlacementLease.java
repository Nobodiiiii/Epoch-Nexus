package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.LongPredicate;
import java.util.function.LongFunction;

/** A native use runs once, on the item owner. Only its peer may fence the prior state. */
final class ZonePlacementLease implements LongPredicate {
    private record Pending(UUID loan, long epoch, long revision, long cell, UUID token, CompletableFuture<Boolean> answer) {}
    private static final AtomicReference<Pending> pending = new AtomicReference<>();
    private final UUID loan;
    private final long epoch, revision;
    private final BiPredicate<UUID,JsonObject> send;
    private final LongFunction<State> observed;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

    ZonePlacementLease(UUID loan, long epoch, long revision, LongFunction<State> observed) {
        this(loan, epoch, revision, ZoneLocalSession::sendInteraction,observed);
    }

    ZonePlacementLease(UUID loan, long epoch, long revision, BiPredicate<UUID,JsonObject> send) {
        this(loan,epoch,revision,send,at -> null);
    }

    private ZonePlacementLease(UUID loan,long epoch,long revision,BiPredicate<UUID,JsonObject> send,LongFunction<State> observed) {
        this.loan = loan;
        this.epoch = epoch;
        this.revision = revision;
        this.send = send;
        this.observed=observed;
    }

    static State expected(JsonObject request) {
        if (!request.has("prior")) return null;
        var properties=new java.util.TreeMap<String,String>();
        for (var entry:request.getAsJsonObject("properties").entrySet())
            properties.put(entry.getKey(),entry.getValue().getAsString());
        return new State(request.get("prior").getAsString(),properties);
    }

    @Override public boolean test(long cell) {
        ZoneWorld.beforeCellReservation();
        var query = new Pending(loan, epoch, revision, cell, UUID.randomUUID(), new CompletableFuture<>());
        if (!pending.compareAndSet(null, query)) {
            Count.WORLD_RESERVATION_BUSY.hit();
            return false;
        }
        long started = System.nanoTime();
        try {
            long wait = Math.min(deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(750));
            var request=AtomicFiles.objectOf("kind", "reserveCell",
                "epoch", epoch, "revision", revision, "cell", cell, "token", query.token.toString());
            var prior=observed.apply(cell);
            if (prior!=null) {
                request.addProperty("prior",prior.name());
                var properties=new JsonObject();
                prior.properties().forEach(properties::addProperty);
                request.add("properties",properties);
            }
            if (wait <= 0) {
                Count.WORLD_RESERVATION_EXPIRED.hit();
                return false;
            }
            if (!send.test(loan,request)) {
                Count.WORLD_RESERVATION_UNSENT.hit();
                return false;
            }
            boolean granted = query.answer.get(wait, TimeUnit.NANOSECONDS);
            if (granted) ZoneItemUse.acquired(loan);
            else Count.WORLD_RESERVATION_REFUSED.hit();
            return granted;
        } catch (InterruptedException interrupted) {
            Count.WORLD_RESERVATION_INTERRUPTED.hit();
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException failed) {
            Count.WORLD_RESERVATION_NO_REPLY.hit();
            return false;
        } finally {
            pending.compareAndSet(query, null);
            com.nobodiiiii.nexus.bridge.TerrainMetrics.record("cellReservation",System.nanoTime()-started);
            ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.CELL_RESERVED, loan, epoch,
                "Reservation", started);
        }
    }

    /** The ledger consumes a boolean, but the play listener needs the exact
     * native result, including a non-consuming PASS or FAIL. */
    static final class Invocation<T> implements java.util.function.BooleanSupplier {
        private final java.util.function.Supplier<T> call;
        private final java.util.function.Predicate<T> consumes;
        private final java.util.function.BooleanSupplier writes;
        T result;
        boolean consumed, written;

        Invocation(java.util.function.Supplier<T> call, java.util.function.Predicate<T> consumes,
                   java.util.function.BooleanSupplier writes) {
            this.call=call;
            this.consumes=consumes;
            this.writes=writes;
        }

        // A clean PASS/FAIL is a native result, not a failed reservation.
        boolean rejected(boolean committed) { return !committed && (result==null || consumed || written); }

        @Override public boolean getAsBoolean() {
            result=call.get();
            written=writes.getAsBoolean();
            consumed=consumes.test(result);
            return consumed;
        }
    }

    /** Runs on the lending server thread with the original player and inventory loan. */
    static void answer(ZoneHandoffControl.Message message, ZoneLoanSource<?> source, LongPredicate reserve) {
        ZoneLocalSession.sendInteraction(message.crossing(), decision(message, source, reserve));
    }

    static JsonObject decision(ZoneHandoffControl.Message message, ZoneLoanSource<?> source, LongPredicate reserve) {
        var data = message.body();
        long epoch = data.get("epoch").getAsLong(), revision = data.get("revision").getAsLong();
        return decision(message, cell -> source != null && source.id.equals(message.crossing()) && source.epoch == epoch
            && source.placement() && source.revision == revision
            && reserve.test(cell));
    }

    static JsonObject decision(ZoneHandoffControl.Message message, LongPredicate reserve) {
        var data = message.body();
        long epoch = data.get("epoch").getAsLong(), revision = data.get("revision").getAsLong();
        long cell = data.get("cell").getAsBigDecimal().longValueExact();
        ZoneCells.pack(ZoneCells.x(cell), ZoneCells.y(cell), ZoneCells.z(cell));
        var token = UUID.fromString(data.get("token").getAsString());
        return AtomicFiles.objectOf("kind", "cellReply", "epoch", epoch, "revision", revision,
            "cell", cell, "token", token.toString(), "allowed", reserve.test(cell));
    }

    /** Reply on the control reader, never enqueue work on the server waiting inside the item callback. */
    static boolean reply(ZoneHandoffControl.Message message) {
        var data = message.body();
        if (!data.has("kind") || !"cellReply".equals(data.get("kind").getAsString())) return false;
        var query = pending.get();
        if (query != null && query.loan.equals(message.crossing()) && query.token.toString().equals(data.get("token").getAsString())
                && query.epoch == data.get("epoch").getAsLong() && query.revision == data.get("revision").getAsLong()
                && query.cell == data.get("cell").getAsLong()) query.answer.complete(data.get("allowed").getAsBoolean());
        return true;
    }
}
