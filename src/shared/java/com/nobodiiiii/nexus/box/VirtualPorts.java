package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import java.util.*;

/** A bounded, server-side cache of interface facades. No facade is registered with a native
 * chunk. Balances and reservations belong to its local chunk and outlive these handles. */
public abstract class VirtualPorts<T> implements AutoCloseable {
    private static final int LIMIT = 512, IDLE = 200;
    public interface Lease {
        long position();
        int ports();
        String instance();
        long gameTime();
        boolean machineTick();
        boolean active();
        boolean exposes(int face, int capability);
        default boolean lookup(int face,int capability,boolean presence) { return exposes(face,capability); }
        boolean writable();
        BoxWire.Stock stock(Kind kind, int face);
        void pull(int face, Resource sample);
        /** Null selects a real local custody balance. A refused direct call always returns zero. */
        default PortCall.Result invoke(PortCall.Query query) { return null; }
        void changed(BoundaryBufferState out, BoundaryBufferState in, int[] routes, long[] expiry);
    }
    private final Thread server = Thread.currentThread();
    private final WorldResources.Host host;
    private final Map<Long,Entry> views = new LinkedHashMap<>(32,.75f,true);
    private boolean closed;
    protected VirtualPorts(WorldResources.Host host) { this.host = host; }

    /** Must return null rather than obtaining a ticket or generating an absent chunk. */
    protected abstract PortStorage storage(long pos);
    protected abstract void dirty(long pos);
    protected abstract int discover(long pos);
    private int advertised(long pos) {
        return Features.PORTS ? discover(pos) & ProxyBlockFlags.ENABLED_PORTS : 0;
    }
    protected boolean machineTick() { return false; }
    /** Optional identity accompanying an already published, nonempty mask. */
    protected long generation(long pos) { return 0; }
    protected boolean query(long pos,long device,Kind kind,int face,boolean presence) { return false; }
    protected PortCall.Result invoke(long pos,long device,PortCall.Query query) { return null; }
    protected abstract WorldResources resources();
    protected abstract T create(Lease lease, PortStorage.Balance saved);
    protected abstract void invalidate(T view);

    private final class Entry implements Lease {
        final long pos;
        int ports;
        final PortStorage page;
        final UUID zone = host.manifest().zoneId();
        final long epoch = host.manifest().scopeEpoch();
        final long device;
        final boolean custodyOnly, direct;
        boolean valid = true;
        long used = host.gameTime();
        T tile;
        Entry(long pos, int ports, PortStorage page,long device,boolean custodyOnly,boolean direct) {
            this.pos = pos;
            this.ports = ports;
            this.page = page;
            this.device = device;
            this.custodyOnly=custodyOnly;
            this.direct=direct;
        }
        public long position() { return pos; }
        public int ports() { return ports; }
        public String instance() { return host.instance(); }
        public long gameTime() { return host.gameTime(); }
        public boolean machineTick() { return active() && VirtualPorts.this.machineTick(); }
        private boolean bound() {
            return server == Thread.currentThread() && valid && !closed && !host.owns(pos)
                && epoch == host.manifest().scopeEpoch() && zone.equals(host.manifest().zoneId()) && storage(pos) == page;
        }
        public boolean active() {
            if (!bound() || resources()==null || !resources().available()) return false;
            var balance=page==null ? null : page.get(pos);
            if (custodyOnly && (balance==null || !balance.remainder())
                || !direct && device!=0 && VirtualPorts.this.machineTick() && generation(pos)!=device
                || !direct && balance==null && advertised(pos)!=ports) return false;
            used = host.gameTime();
            return true;
        }
        @Override public boolean lookup(int face,int capability,boolean presence) {
            if (!direct || page!=null && page.get(pos)!=null) return exposes(face,capability);
            if (!active() || face< -1 || face>5) return false;
            Kind kind=Kind.values()[Integer.numberOfTrailingZeros(capability)];
            if (!Features.port(kind) || !query(pos,device,kind,face,presence)) return false;
            if (!presence) ports |= capability << (3*(face+1));
            return true;
        }
        public boolean exposes(int face, int capability) {
            if (!active() || (TerrainCell.capabilities(ports,face) & capability)==0) return false;
            var balance=page==null ? null : page.get(pos);
            return balance==null || !balance.remainder()
                || (capability & (1<<Kind.ITEM.ordinal()))!=0 && face==balance.remainderFace();
        }
        public boolean writable() {
            if (page==null || !active() || !resources().transfers()) return false;
            var balance=page.get(pos);
            int enabled=ports & ProxyBlockFlags.ENABLED_PORTS;
            return enabled!=0 && (balance==null || !balance.remainder()) && (direct || advertised(pos)==enabled);
        }
        public BoxWire.Stock stock(Kind kind, int face) {
            return !custodyOnly && exposes(face,1 << kind.ordinal()) ? resources().stock(pos,kind,face) : null;
        }
        public void pull(int face, Resource sample) {
            if (writable() && exposes(face,1 << sample.kind().ordinal())) resources().pull(pos,face,sample);
        }
        @Override public PortCall.Result invoke(PortCall.Query query) {
            if (!bound() || !exposes(query.face(),1<<query.kind().ordinal())) return PortCall.Result.ZERO;
            var balance=page==null ? null : page.get(pos);
            if (balance!=null) {
                if ((balance.remainder() || !Features.port(query.kind())) && query.requiresInput())
                    return PortCall.Result.ZERO;
                return null;
            }
            if (!Features.port(query.kind())) return PortCall.Result.ZERO;
            return VirtualPorts.this.invoke(pos,device,query);
        }
        public void changed(BoundaryBufferState out, BoundaryBufferState in, int[] routes, long[] expiry) {
            if (!bound() || page == null) throw new IllegalStateException("Virtual port no longer owns its local chunk");
            var value = new PortStorage.Balance(zone,ports,out,in,routes,expiry);
            if (value.position()!=pos || !instance().equals(out.endpoint().instanceId()))
                throw new IllegalArgumentException("Virtual port address mismatch");
            page.update(value);
            dirty(pos);
            resources().changed(pos);
        }
        void retire() {
            valid = false;
            if (resources() != null) resources().forget(pos);
            if (tile != null) invalidate(tile);
        }
    }

    /** Read the current projection. Settlement may also have to recover a previous balance
     * after the provider has disappeared, before a fresh snapshot is available. */
    public T lookup(long pos) {
        return lookup(pos,0,0);
    }

    /** A provider identity can precede Forge's first capability lookup. Only
     * explicit successful lookups extend that generation's authorized faces. */
    public T lookup(long pos,long device,int granted) {
        if (server != Thread.currentThread() || closed || host.owns(pos)) return null;
        var page = storage(pos);
        var saved = page == null ? null : page.get(pos);
        if (saved != null && (!saved.zone().equals(host.manifest().zoneId())
            || !saved.outgoing().endpoint().instanceId().equals(host.instance()))) return null;
        // Preserve the original face mask with actual local stock until the last extraction.
        if (saved!=null) device=0;
        boolean direct=device!=0;
        int bits = saved!=null ? saved.ports() : direct ? granted : advertised(pos);
        if (!direct && saved==null && bits!=0) device=generation(pos);
        boolean custodyOnly=saved!=null && saved.remainder();
        var entry = views.get(pos);
        if (entry!=null && saved==null && !direct && entry.direct) return null;
        if (entry != null && (!direct && entry.ports!=bits || entry.page != page || entry.custodyOnly!=custodyOnly
                || !entry.bound() || entry.device!=device || entry.direct!=direct)) {
            views.remove(pos);
            entry.retire();
            entry = null;
        }
        if (bits==0 && device==0) return null;
        if (entry == null) {
            if (views.size() >= LIMIT) {
                var oldest = views.values().iterator().next();
                views.remove(oldest.pos);
                oldest.retire();
            }
            entry = new Entry(pos,bits,page,device,custodyOnly,direct);
            entry.tile = create(entry,saved);
            views.put(pos,entry);
        }
        entry.ports |= bits;
        entry.used = host.gameTime();
        return entry.tile;
    }

    public void unload(int x, int z) {
        if (server == Thread.currentThread()) removeIf(entry -> ZoneCells.x(entry.pos)>>4 == x && ZoneCells.z(entry.pos)>>4 == z);
    }
    public void retire(long pos) { retire(pos,Long.MAX_VALUE); }
    public enum Retirement { MISSING, NEWER, REMOVED }
    /** A synchronous lookup can overtake an older revocation on the terrain stream. */
    public Retirement retire(long pos,long through) {
        if (server != Thread.currentThread()) return Retirement.MISSING;
        var entry=views.get(pos);
        if (entry==null) return Retirement.MISSING;
        if (entry.device>through) return Retirement.NEWER;
        views.remove(pos);
        entry.retire();
        return Retirement.REMOVED;
    }
    public boolean holds(long pos) {
        var page = storage(pos);
        return page != null && page.get(pos) != null;
    }

    public enum Custody { NONE, AFFECTED, BLOCKED }

    /** Balances belong to a native chunk page. A single rectangular edit can
     * change that page's lease in the selected columns and their projected face
     * columns. Include the entire storage column, even for clipped heights. */
    public record EditArea(int minX,int maxX,int minZ,int maxZ,UUID plot) {
        public static EditArea of(ZoneBounds change) {
            if (change==null) return null; // a whole-mount operation
            return new EditArea(change.minX,change.maxX,change.minZ,change.maxZ,change.plotId());
        }
        public Custody held(long pos,ResourceScope scope) {
            int x=ZoneCells.x(pos) >> 4, z=ZoneCells.z(pos) >> 4;
            boolean insideX=x>=(minX>>4) && x<=((maxX-1)>>4);
            boolean insideZ=z>=(minZ>>4) && z<=((maxZ-1)>>4);
            boolean projected=insideX && z>=((minZ-1)>>4) && z<=(maxZ>>4)
                || insideZ && x>=((minX-1)>>4) && x<=(maxX>>4);
            if (!projected && plot==null) return Custody.NONE;
            var space=scope.portSpace(pos);
            if (plot!=null && plot.equals(space)) return Custody.BLOCKED;
            if (!projected) return Custody.NONE;
            return space==null && plot==null ? Custody.AFFECTED : Custody.BLOCKED;
        }
    }

    private enum Scan { RESUME, ANY, EDIT }

    /** Requeue restored balances without hydrating every facade or loading any column.
     * A chunk reconstructed at the same coordinates is a new, independently verified page. */
    private Custody custody(Scan scan,EditArea area) {
        ResourceScope scope=null;
        Custody result=Custody.NONE;
        for (var page : PortStorage.occupied()) {
            for (long pos : page.positions()) {
                var saved = page.get(pos);
                if (saved==null) continue;
                boolean bound=saved.zone().equals(host.manifest().zoneId())
                    && saved.outgoing().endpoint().instanceId().equals(host.instance());
                if (!bound && scan!=Scan.EDIT || storage(pos)!=page) continue;
                // A foreign page is irrelevant. A foreign balance on this
                // exact resident page has no demonstrable current binding.
                if (!bound) return Custody.BLOCKED;
                if (scan==Scan.RESUME) {
                    if (!host.owns(pos)) resources().changed(pos);
                    continue;
                }
                if (area==null || saved.outgoing().reserved() || saved.incoming().reserved()) return Custody.BLOCKED;
                if (scope==null) {
                    scope=host.portScope();
                    var layout=host.manifest();
                    if (!scope.zoneId().equals(layout.zoneId()) || scope.scopeEpoch()!=layout.scopeEpoch()
                            || scope.layoutRevision()!=layout.layoutRevision()) return Custody.BLOCKED;
                }
                // A balance can outlive its facade. Check the resident page and
                // both ownership views without creating a handler or a ticket.
                if (host.owns(pos) || scope.ownsPort(pos,host.special())) return Custody.BLOCKED;
                var hit=area.held(pos,scope);
                if (hit==Custody.BLOCKED) return hit;
                // A later reservation or invalid binding overrides local refusal.
                if (hit==Custody.AFFECTED) result=hit;
            }
        }
        return result;
    }
    public boolean hasCustody() { return !closed && custody(Scan.ANY,null)!=Custody.NONE; }
    public Custody editCustody(EditArea area) {
        if (closed || server!=Thread.currentThread()) return Custody.BLOCKED;
        return custody(Scan.EDIT,area);
    }

    public void tick() {
        long now = host.gameTime();
        if (now % 20 != 0 || closed) return;
        removeIf(e -> !e.bound() || e.device==0 && (now-e.used>=IDLE || e.used>now));
        if (Features.PORTS && resources() != null && resources().transfers()) custody(Scan.RESUME,null);
    }
    private void removeIf(java.util.function.Predicate<Entry> stale) {
        var retired = new ArrayList<Entry>();
        views.values().removeIf(entry -> {
            if (!stale.test(entry)) return false;
            retired.add(entry);
            return true;
        });
        for (var e : retired) e.retire();
    }
    public int size() { return views.size(); }
    public void clear() { removeIf(e -> true); }
    @Override public void close() { closed = true; clear(); }
}
