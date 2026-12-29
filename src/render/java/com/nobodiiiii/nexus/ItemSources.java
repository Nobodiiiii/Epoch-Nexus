package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.PortableItem;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Executor;

/** Visual hints are replaceable. Native stack matching sees only the stable reference.
 * A cold lookup may miss a picture but must never block a game thread or reject an item. */
final class ItemSources {
    private static final int LIMIT=4096;
    private final Map<String,String> sources=new LinkedHashMap<>(128,.75f,true);
    private final Map<String,Long> missing=new LinkedHashMap<>();
    private final Set<String> loading=new HashSet<>();
    private final ItemIconStore store;
    private final Executor executor;
    private volatile long generation;

    ItemSources(ItemIconStore store,Executor executor) { this.store=store; this.executor=executor; }

    void remember(PortableItem item) throws IOException {
        if (!item.icon().isEmpty()) bind(item.identity().reference(),item.icon());
    }

    private synchronized void bind(String reference,String key) {
        sources.put(reference,key);
        missing.remove(reference);
        if (sources.size()>LIMIT) sources.remove(sources.keySet().iterator().next());
    }

    synchronized String peek(String reference) {
        return ItemIconStore.reference(reference) ? sources.getOrDefault(reference,"") : reference;
    }

    synchronized void reset() {
        generation++;
        sources.clear();
        missing.clear();
        loading.clear();
    }

    synchronized String lookup(String reference) {
        String known=peek(reference);
        if (!known.isEmpty() || reference.isEmpty() || loading.size()>=16
                || System.nanoTime()<missing.getOrDefault(reference,Long.MIN_VALUE) || !loading.add(reference)) return known;
        long requested=generation;
        executor.execute(() -> {
            if (requested!=generation) return;
            String key=null;
            try { key=store.source(reference); }
            catch (IOException | RuntimeException unavailable) { /* Image not baked yet or evicted. */ }
            synchronized (this) {
                if (requested!=generation) return;
                loading.remove(reference);
                if (sources.containsKey(reference)) return;
                if (key!=null) bind(reference,key);
                else {
                    missing.put(reference,System.nanoTime()+1_000_000_000L);
                    if (missing.size()>LIMIT) missing.remove(missing.keySet().iterator().next());
                }
            }
        });
        return "";
    }
}
