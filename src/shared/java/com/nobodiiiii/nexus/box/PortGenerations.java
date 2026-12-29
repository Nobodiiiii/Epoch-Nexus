package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.Predicate;

/** Owner-thread device leases. A coordinate/registry name is never a provider identity.
 * Explicit invalidation also handles a remove/reinsert of the very same native object. */
public final class PortGenerations {
    private static final AtomicLong NEXT = new AtomicLong();
    private static final int LIMIT = 16384;
    /** An explicit native lookup binds the returned interface to its provider. */
    public record Handler(Object value,Object identity,BooleanSupplier lifetime,java.util.function.Consumer<Runnable> listen) {
        public Handler(Object value,Object identity,BooleanSupplier lifetime) { this(value,identity,lifetime,null); }
        public Handler(Object value) { this(value,value,null); }
        public static <T> Handler watched(Object value,T token,Predicate<T> present) {
            return watched(value,token,present,null);
        }
        public static <T> Handler watched(Object value,T token,Predicate<T> present,java.util.function.Consumer<Runnable> listen) {
            var weak=new WeakReference<>(token);
            return new Handler(value,token,() -> {
                T current=weak.get();
                return current!=null && present.test(current);
            },listen);
        }
    }
    private record Bound(WeakReference<Object> identity,BooleanSupplier lifetime,CapabilitySession.Access endpoint) {}
    private record Device(WeakReference<Object> provider, int mask, long serial,
                          Bound[] handlers, BooleanSupplier lifetime) {
        boolean live() {
            if (lifetime!=null) return lifetime.getAsBoolean();
            for (var h : handlers)
                if (h!=null && h.lifetime!=null && !h.lifetime.getAsBoolean()) return false;
            return true;
        }
    }
    private final LinkedHashMap<Long,Device> devices = new LinkedHashMap<>();
    private java.util.function.BiConsumer<Long,Long> invalidated;
    public void onInvalidated(java.util.function.BiConsumer<Long,Long> notify) { invalidated=notify; }
    private final LongFunction<BooleanSupplier> watch;

    public PortGenerations() { this(null); }
    /** A position-based API may issue a fresh wrapper on every lookup. Keep the
     * loader's invalidation listener alive for exactly this device generation. */
    public PortGenerations(LongFunction<BooleanSupplier> watch) { this.watch=watch; }

    public long observe(long position,Object provider,int mask) {
        if (mask==0 || provider==null) {
            devices.remove(position);
            return 0;
        }
        return device(position,provider,mask).serial;
    }

    private Device device(long position,Object provider,int mask) {
        if (mask>>>21!=0) throw new IllegalArgumentException("Invalid device mask");
        var device = devices.get(position);
        if (device!=null && device.live() && device.provider.get()==provider && device.mask==mask) return device;
        if (device!=null) revoke(position);
        else if (devices.size()>=LIMIT) revoke(devices.keySet().iterator().next());
        long serial = NEXT.incrementAndGet();
        var lifetime=watch==null ? null : java.util.Objects.requireNonNull(watch.apply(position));
        device=new Device(new WeakReference<>(provider),mask,serial,new Bound[provider==null ? 0 : 21],lifetime);
        devices.put(position,device);
        return device;
    }

    /** Presence grants no face. Even an empty positional lookup must hear the
     * next native invalidation, without probing any other capability. */
    long describe(long position,Object provider,int declared) {
        var device=device(position,provider,declared);
        return provider==null ? 0 : device.serial;
    }

    long attach(long pos,long token,PortCall.Query q,Handler handler,CapabilitySession.Access endpoint) {
        var device=devices.get(pos);
        if (device==null || token!=device.serial || !device.live()) return 0;
        int index=3*(q.face()+1)+q.kind().ordinal();
        var old=device.handlers[index];
        if (handler==null || handler.value==null || handler.identity==null
                || handler.lifetime!=null && !handler.lifetime.getAsBoolean()) {
            if (old!=null) {
                revoke(pos);
                describe(pos,endpoint.provider(),endpoint.ports());
            }
            return 0;
        }
        // A NeoForge position owns its wrappers. On Forge, replacing the
        // native token must never redirect a previously returned handler.
        if (old!=null && device.lifetime==null && old.identity.get()!=handler.identity) {
            revoke(pos);
            device=device(pos,endpoint.provider(),endpoint.ports());
            old=null;
        }
        device.handlers[index]=new Bound(new WeakReference<>(handler.identity),handler.lifetime,endpoint);
        if (handler.listen!=null && old==null) listen(handler,pos,device.serial);
        return devices.get(pos)==device ? device.serial : 0;
    }

    private void listen(Handler handler,long pos,long serial) {
        var weak=new WeakReference<>(this);
        handler.listen.accept(() -> {
            var owner=weak.get();
            if (owner!=null) owner.revoke(pos,serial);
        });
    }

    void revoke(long pos,long serial) {
        var current=devices.get(pos);
        if (current!=null && current.serial==serial) revoke(pos);
    }

    /** Reject stale grants before entering a native getter. A dynamic lookup
     * already returned its handler. Only declared ports need a first binding. */
    CapabilitySession.Access bound(long pos,long serial,PortCall.Query q,CapabilitySession.Host host) {
        var device=devices.get(pos);
        if (device==null || device.serial!=serial || device.handlers.length==0) return null;
        var entry=device.handlers[3*(q.face()+1)+q.kind().ordinal()];
        if (entry!=null && entry.endpoint!=null) {
            if (device.live() && entry.endpoint.current()) return entry.endpoint;
            revoke(pos,serial);
            return null;
        }
        if ((TerrainCell.capabilities(device.mask,q.face()) & 1<<q.kind().ordinal())==0) return null;
        var access=host.access(pos);
        return access!=null && permits(pos,serial,access.provider(),q.face(),q.kind())
            && bind(pos,serial,q.face(),q.kind(),access.handler(q)) ? access : null;
    }

    public boolean permits(long position,long serial,Object provider,int face,BoundaryTransferLedger.Kind kind) {
        var device = devices.get(position);
        if (device==null || device.serial!=serial) return false;
        if (provider==null || !device.live() || device.provider.get()!=provider) {
            revoke(position);
            return false;
        }
        return face>=-1 && face<=5 && ((TerrainCell.capabilities(device.mask,face) & (1<<kind.ordinal()))!=0
                || device.handlers[3*(face+1)+kind.ordinal()]!=null);
    }

    public boolean revoke(long position) {
        var removed=devices.remove(position);
        if (removed==null) return false;
        Count.PORT_REVOKED.hit(position,null);
        if (invalidated!=null) invalidated.accept(position,removed.serial);
        return true;
    }

    /** A new authenticated lane needs fresh grants even if the native
     * machines, world, layout and control connection all survived. */
    void newConnection() {
        Count.PORT_REBOUND.add(devices.size());
        if (invalidated!=null) devices.forEach((pos,device) -> invalidated.accept(pos,device.serial));
        devices.clear();
    }

    /** One handler identity per actual face and kind. A tile can replace a capability
     * without changing its registry state, its public mask or the tile identity. */
    public boolean bind(long position,long serial,int face,BoundaryTransferLedger.Kind kind,Object handler) {
        return bind(position,serial,face,kind,new Handler(handler));
    }

    public boolean bind(long position,long serial,int face,BoundaryTransferLedger.Kind kind,Handler handler) {
        var device=devices.get(position);
        if (device==null || !device.live() || device.serial!=serial || face < -1 || face>5
            || (TerrainCell.capabilities(device.mask,face) & (1<<kind.ordinal()))==0) return false;
        if (handler==null || handler.value==null || handler.identity==null
            || handler.lifetime!=null && !handler.lifetime.getAsBoolean()) {
            devices.remove(position);
            return false;
        }
        if (device.lifetime!=null) return true;
        int index=(face+1)*3+kind.ordinal();
        var observed=device.handlers[index];
        if (observed!=null && observed.identity.get()!=handler.identity) {
            devices.remove(position);
            return false;
        }
        if (observed==null) device.handlers[index]=new Bound(new WeakReference<>(handler.identity),handler.lifetime,null);
        return true;
    }

    public void unload(int x,int z) {
        unload(pos -> ZoneCells.x(pos)>>4==x && ZoneCells.z(pos)>>4==z);
    }
    public void unload(int x,int y,int z) {
        unload(pos -> ZoneCells.x(pos)>>4==x && ZoneCells.y(pos)>>4==y && ZoneCells.z(pos)>>4==z);
    }
    private void unload(java.util.function.LongPredicate matches) {
        devices.entrySet().removeIf(entry -> {
            if (!matches.test(entry.getKey())) return false;
            Count.PORT_UNLOADED.hit(entry.getKey(),null);
            if (invalidated!=null) invalidated.accept(entry.getKey(),entry.getValue().serial);
            return true;
        });
    }
}
