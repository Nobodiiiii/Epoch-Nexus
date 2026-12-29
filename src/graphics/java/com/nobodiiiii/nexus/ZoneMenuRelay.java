package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.LoopbackHub.Lease;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.Type;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Screen;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Event;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind;

import java.util.ArrayDeque;

/** One advertised native menu generation. No authority or inventory moves on this channel. */
final class ZoneMenuRelay {
    private static void error(String detail) {
        ZoneLocalSession.platform().bridge().diagnostics.put("zoneUiInputError",detail);
    }

    /** Input is bound before enqueue. A replacement view starts with an empty inbox. */
    static final class Receiver {
        final Lease lease;
        private final Screen binding;
        private final long geometry;
        private final ZonePlayGate.Menu menu;
        private final String interaction;
        private final ArrayDeque<Event> inputs = new ArrayDeque<>();
        private final int capacity;
        private final ZoneScreenWire.Cursor cursor = new ZoneScreenWire.Cursor();
        private volatile String stop;
        private boolean dispatching;

        Receiver(Lease lease, Screen binding, long geometry, ZonePlayGate.Menu menu, int capacity) {
            this.lease = lease;
            this.binding = binding;
            this.geometry = geometry;
            this.menu = menu;
            this.interaction = binding.id().interaction().toString();
            this.capacity = capacity;
        }

        void receive(Lease sender, JsonObject data, boolean input) {
            if (sender != lease || stop != null || menu.rejected()) return;
            try {
                if (geometry != data.get("geometry").getAsBigDecimal().longValueExact()
                    || binding.menu() != data.get("menu").getAsBigDecimal().intValueExact()
                    || !interaction.equals(data.get("interaction").getAsString())) return;
                if (input) {
                    Event event = Event.read(data);
                    if (binding.id().epoch() == event.epoch() && binding.revision() == event.revision()) enqueue(event);
                    return;
                }
                if (data.get("reject").getAsBoolean() && generation(data)) stop("前台无法继续显示或操作远程菜单");
            } catch (RuntimeException malformed) {
                if (generation(data)) stop(malformed.toString());
                else error(malformed.toString());
            }
        }

        private boolean generation(JsonObject data) {
            try {
                return binding.id().epoch() == data.get("epoch").getAsBigDecimal().longValueExact()
                    && binding.revision() == data.get("revision").getAsBigDecimal().intValueExact()
                    && geometry == data.get("geometry").getAsBigDecimal().longValueExact()
                    && binding.menu() == data.get("menu").getAsBigDecimal().intValueExact()
                    && interaction.equals(data.get("interaction").getAsString());
            } catch (RuntimeException malformed) { return false; }
        }

        private synchronized void enqueue(Event event) {
            if (stop != null) return;
            if (inputs.size() >= capacity) stop("远程菜单接收队列已满");
            else inputs.addLast(event);
        }

        private synchronized void stop(String reason) {
            stop = reason;
            if (!dispatching && inputs.isEmpty()) reject(reason);
        }

        /** No ordered prefix can be delivered once its viewport is invalid. */
        synchronized void unavailable() {
            if (stop == null) return;
            inputs.clear();
            if (!dispatching) reject(stop);
        }

        void reject(String reason) {
            if (!menu.reject(this)) return;
            Count.BLOCK_MENU_REJECTED.hit();
            error(reason);
        }

        synchronized Event next() {
            if (dispatching || inputs.isEmpty() || !menu.current(this)) return null;
            while (!inputs.isEmpty()) {
                Event event = inputs.removeFirst();
                if (cursor.accept(event,binding.id().epoch(),binding.revision())) {
                    dispatching = true;
                    return event;
                }
            }
            if (stop != null) reject(stop);
            return null;
        }

        // An empty queue alone cannot certify completion of the last native callback.
        synchronized void dispatched() {
            dispatching = false;
            if (stop != null && inputs.isEmpty()) reject(stop);
        }
    }

    private final Screen binding;
    private final long geometry;
    private final Lease lease;
    private final ArrayDeque<Event> pending = new ArrayDeque<>();
    private long sequence, previousAttempt, waiting;
    private boolean shown, failed;
    private JsonObject refusal;

    ZoneMenuRelay(Screen binding, long geometry, Lease lease) {
        this.binding = binding;
        this.geometry = geometry;
        this.lease = lease;
    }

    void event(Kind kind, double x, double y, double amount, int code, int scan, int action, int modifiers) {
        if (failed) return;
        if (kind==Kind.MOVE && !pending.isEmpty() && pending.peekLast().kind()==Kind.MOVE) pending.removeLast();
        if (pending.size()>=64) {
            reject("远程菜单发送队列已满");
            return;
        }
        pending.add(new Event(binding.id().epoch(),binding.revision(),++sequence,kind,x,y,amount,code,scan,action,modifiers));
        flush();
    }

    void clear() { pending.clear(); }

    /** The single unsent refusal survives an input-focus change. Once admitted
     * to the ordered link it must never be sent again. */
    void flushRefusal(ZoneFrameSync frames, ZoneFrameSync.Config config) {
        if (refusal != null && frames.connectedLease() == lease && frames.ownsAuthority(config)
                && config.epoch() == binding.id().epoch() && config.uiEpoch() == geometry
                && ZoneLocalSession.sendPeer(Type.UI_STATE,binding.id().session(),refusal)) refusal = null;
    }

    void flush() {
        while (!pending.isEmpty()) {
            var data = ZoneScreenWire.input(binding,geometry,pending.peek());
            if (!ZoneLocalSession.sendPeer(Type.UI_INPUT,binding.id().session(),data)) return;
            if (pending.remove().kind()==Kind.USE_RELEASE) ZoneHeldUse.sentScreenRelease(binding.id().interaction());
        }
    }

    private void reject(String detail) {
        pending.clear();
        failed = true;
        error(detail);
        refusal = ZoneScreenWire.state(binding,geometry,false);
        refusal.addProperty("reject",true);
    }

    /** Count visible attempts for this geometry's first image. A long interval
     * costs at most one notice period, even on a consistently slow renderer. */
    void painted(ZoneFrameSync.Config config, int revision, boolean visible, boolean success) {
        if (shown || failed || revision != binding.revision() || config.uiEpoch() != geometry
                || config.epoch() != binding.id().epoch()) return;
        var session = ZoneLocalSession.state();
        var frames = ZoneRenderSession.frames();
        if (!visible || session == null || session.localPaused() || session.pausedByPeer()
                || frames == null || frames.connectedLease() != lease) {
            previousAttempt = 0;
            return;
        }
        if (success) { shown = true; return; }
        long now = System.nanoTime(), elapsed = now - previousAttempt;
        if (previousAttempt != 0 && elapsed > 0) waiting += Math.min(elapsed,200_000_000L);
        previousAttempt = now;
        if (waiting >= ZonePlayGate.Menu.PRESENT_TIMEOUT) {
            Count.BLOCK_MENU_TIMEOUT.hit();
            reject("前台未能显示远程菜单首帧");
        }
    }
}
