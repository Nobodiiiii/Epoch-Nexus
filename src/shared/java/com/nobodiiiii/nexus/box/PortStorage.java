package com.nobodiiiii.nexus.box;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Only local custody is saved with the local chunk. A read or matching an interface never
 * creates a persistent entry. Snapshots cannot retain a world, handler, or block entity. */
public final class PortStorage {
    // Chunk load may run before a server session exists. Hold no strong reference to the
    // chunk or page. Callers must verify the zone, instance and current resident page.
    private static final Set<PortStorage> OCCUPIED = Collections.newSetFromMap(new WeakHashMap<>());
    static List<PortStorage> occupied() {
        synchronized (OCCUPIED) { return new ArrayList<>(OCCUPIED); }
    }
    private void index() {
        synchronized (OCCUPIED) {
            if (balances.isEmpty()) OCCUPIED.remove(this);
            else OCCUPIED.add(this);
        }
    }
    public record Balance(UUID zone, int ports, BoundaryBufferState outgoing, BoundaryBufferState incoming,
                          int[] routes, long[] expiry) {
        public Balance {
            Objects.requireNonNull(zone);
            if (ports <= 0 || ports >>> 21 != 0 || !outgoing.endpoint().equals(incoming.endpoint())
                || routes.length != 6 || expiry.length != 3) throw new IllegalArgumentException("Invalid virtual port balance");
            for (int route : routes) if (route < 0 || route > 7) throw new IllegalArgumentException("Invalid port face");
            routes = routes.clone();
            expiry = expiry.clone();
        }
        @Override public int[] routes() { return routes.clone(); }
        @Override public long[] expiry() { return expiry.clone(); }
        public boolean held() { return outgoing.hasCustody() || incoming.hasCustody(); }
        /** A void inventory setter already relinquished the whole offer. Its remainder
         * belongs to this local chunk, with no right to forward it to another provider. */
        boolean remainder() {
            return expiry[Kind.ITEM.ordinal()]==Long.MIN_VALUE && incoming.holds(Kind.ITEM);
        }
        int remainderFace() { return routes[3+Kind.ITEM.ordinal()]-2; }
        public long position() {
            var at = outgoing.endpoint();
            return ZoneCells.pack(at.x(),at.y(),at.z());
        }
        private JsonObject encode() {
            var result = new JsonObject();
            result.addProperty("zone",zone.toString());
            result.addProperty("ports",ports);
            result.add("out",outgoing.json());
            result.add("in",incoming.json());
            var encoded = new JsonArray();
            for (int v : routes) encoded.add(v);
            for (long v : expiry) encoded.add(v);
            result.add("route",encoded);
            return result;
        }
        private static Balance decode(JsonObject obj) {
            var saved = obj.getAsJsonArray("route");
            if (saved.size() != 9) throw new IllegalArgumentException("Invalid port routing");
            int[] routes = new int[6];
            long[] expiry = new long[3];
            for (int i=0;i<6;i++) routes[i] = saved.get(i).getAsInt();
            for (int i=0;i<3;i++) expiry[i] = saved.get(i+6).getAsLong();
            return new Balance(UUID.fromString(obj.get("zone").getAsString()),obj.get("ports").getAsInt(),
                BoundaryBufferState.read(obj.getAsJsonObject("out")).reservationsOnly(),
                BoundaryBufferState.read(obj.getAsJsonObject("in")).reservationsOnly(),routes,expiry);
        }
    }

    private final Map<Long,Balance> balances = new LinkedHashMap<>();
    public synchronized Balance get(long pos) { return balances.get(pos); }
    public synchronized void update(Balance value) {
        long pos = value.position();
        var prior = balances.get(pos);
        if (prior != null && (!prior.zone.equals(value.zone) || !prior.outgoing.endpoint().equals(value.outgoing.endpoint())))
            throw new IllegalStateException("Different world owns the saved port balance");
        boolean empty = balances.isEmpty();
        if (value.held()) balances.put(pos,value);
        else balances.remove(pos);
        if (empty != balances.isEmpty()) index();
    }
    public synchronized List<Long> positions() { return List.copyOf(balances.keySet()); }
    public synchronized byte[] snapshot() {
        if (balances.isEmpty()) return null;
        var list = new JsonArray();
        for (var value : balances.values()) list.add(value.encode());
        return list.toString().getBytes(StandardCharsets.UTF_8);
    }
    public static PortStorage read(byte[] data, int cx, int cz) {
        var result = new PortStorage();
        if (data != null && data.length > 0) {
            for (var item : new JsonParser().parse(new String(data,StandardCharsets.UTF_8)).getAsJsonArray()) {
                var value = Balance.decode(item.getAsJsonObject());
                var at = value.outgoing.endpoint();
                if (!value.held() || at.x() >> 4 != cx || at.z() >> 4 != cz
                    || result.balances.put(value.position(),value) != null)
                    throw new IllegalArgumentException("Invalid port chunk or duplicate balance");
            }
        }
        if (!result.balances.isEmpty()) result.index();
        return result;
    }
}
