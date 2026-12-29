package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.util.UUID;

/**
 * One coordinator-owned arrival. A durable READY decision and its native delivery
 * are separate: never redo the decision after an ambiguous command reply.
 */
public final class ZoneArrival {
    public interface Delivery {
        void publish(ZoneProtocol.PlayerAuthority authority) throws Exception;
        void release(String scope, UUID crossing, long oldEpoch) throws Exception;
        void apply(String scope, UUID crossing, long epoch, boolean focused) throws Exception;
    }

    private final UUID crossing;
    private final long epoch;
    private final String source, target;
    private final JsonObject from;
    private ZoneProtocol.PlayerAuthority decided;
    private Boolean focus;
    private boolean published, released, applied;

    public ZoneArrival(UUID crossing, long epoch, String source, String target, JsonObject from) {
        this.crossing = crossing;
        this.epoch = epoch;
        this.source = ZoneProtocol.requireScope(source);
        this.target = ZoneProtocol.requireScope(target);
        if (source.equals(target) || epoch < 1 || crossing == null) throw new IllegalArgumentException("Invalid arrival");
        this.from = from == null ? null : from.deepCopy();
    }

    /** An explicit evacuation has an already validated main landing and must finish there. */
    public static ZoneArrival evacuation(UUID crossing, long epoch, String source) {
        var arrival = new ZoneArrival(crossing, epoch, source, ZoneProtocol.MAIN, null);
        arrival.focus = true;
        return arrival;
    }

    public UUID crossing() { return crossing; }
    public long epoch() { return epoch; }
    public String target() { return target; }
    public boolean focused() { return Boolean.TRUE.equals(focus); }

    /** False if this crossing was aborted or already superseded before the timeout. */
    public boolean complete(ZonePlayerHandoff driver, boolean focused, Delivery delivery) throws Exception {
        if (applied) return true;
        if (decided == null) {
            var current = driver.authority();
            if (current == null || current.playerEpoch != epoch || !crossing.equals(current.crossingId)
                || !target.equals(current.scope)) return false;
            if (focus == null) focus = focused;
            var result = driver.resolvePresentation(crossing, epoch, focus, source, from);
            if (result == null) throw new IOException("跨界前台回执与持久玩家写权不一致");
            decided = result.authority();
        }
        var current = driver.authority();
        if (current == null || current.phase != ZoneProtocol.Phase.READY
            || current.playerEpoch != decided.playerEpoch || !current.scope.equals(decided.scope))
            throw new IOException("跨界结算时玩家写权已改变");
        if (!published) {
            delivery.publish(decided);
            published = true;
        }
        if (!focus && !released) {
            delivery.release(target, crossing, epoch);
            released = true;
        }
        delivery.apply(decided.scope, crossing, decided.playerEpoch, focus);
        applied = true;
        return true;
    }
}
