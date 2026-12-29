package com.nobodiiiii.nexus.terrain;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;

/** Estimated memory held by readers of replaced immutable pages. One marker per shared
 * version, never one counter per lookup. Consumers keep the marker and data, not the world.
 * Pending collection is conservatively charged until the reference queue reports release. */
final class TerrainRetention {
    private final WeakHashMap<Object,Object> exposed=new WeakHashMap<>();
    private final ReferenceQueue<Object> released=new ReferenceQueue<>();
    private final Set<Held> retired=new HashSet<>();
    private long bytes;

    private final class Held extends WeakReference<Object> {
        final long amount;
        Held(Object marker,long amount) {
            super(marker,released);
            this.amount=amount;
        }
    }

    Object pin(Object page) {
        if (page==null || page instanceof TerrainPage base && base.constant()) return null;
        return exposed.computeIfAbsent(page,ignored -> new Object());
    }

    /** True when a published snapshot can still reference this page. */
    boolean release(Object page,long amount) {
        if (page==null || exposed.isEmpty()) return false;
        var marker=exposed.remove(page);
        if (marker==null) return false;
        var held=new Held(marker,amount+80);
        retired.add(held);
        bytes+=held.amount;
        return true;
    }

    long memory() {
        for (;;) {
            var item=(Held)released.poll();
            if (item==null) return bytes+exposed.size()*80L;
            if (retired.remove(item)) bytes-=item.amount;
        }
    }
}
