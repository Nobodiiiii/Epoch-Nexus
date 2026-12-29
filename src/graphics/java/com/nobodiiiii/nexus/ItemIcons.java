package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.VisualExchange;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.ItemIconStore.Picture;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.nobodiiiii.nexus.bridge.ItemModelStore;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static com.nobodiiiii.nexus.bridge.ItemIconStore.SIZE;

/** One producer per native registry. Only the render thread touches textures and native renderers. */
final class ItemIcons<T> {
    // Keep the 4096-icon working set, but allocate 4 MiB at a time for small inventories.
    static final int SIDE = 16, PAGE_SIZE = SIDE * SIZE, PER_PAGE = SIDE * SIDE, PAGES = 16;
    static final int TOTAL_PAGES = PAGES + ItemModels.PAGES;
    private static final int LIMIT = PAGES * PER_PAGE;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Nexus item icons");
        thread.setDaemon(true);
        return thread;
    });

    record Tile(int index, String name) {
        int page() { return index / PER_PAGE; }
        int x() { return index % SIDE * SIZE; }
        int y() { return index % PER_PAGE / SIDE * SIZE; }
        float u(int edge) { return (x() + 0.5f + edge * (SIZE - 1)) / PAGE_SIZE; }
        // Captures keep OpenGL's bottom-to-top row order.
        float v(int edge) { return (y() + 0.5f + edge * (SIZE - 1)) / PAGE_SIZE; }
    }

    interface Renderer<T> extends ItemModels.Atlas {
        Picture capture(T stack);
        ItemMesh.Snapshot captureModel(T stack);
        void upload(Tile tile, byte[] data);
        void release();
    }

    final ItemModels models;
    final ItemSources sources;
    private final String local;
    private final ItemIconStore store;
    private record Pending<T>(String reference,T stack) {}
    private record Key(ItemIdentity item,String instance,String payload,String key) {}
    private volatile Key lastKey;
    private final Map<String,Pending<T>> pending = new LinkedHashMap<>();
    private final Map<String,Long> baked = new LinkedHashMap<>(128, .75f, true);
    private final Map<String,Tile> tiles = new LinkedHashMap<>(128, .75f, true);
    private final Map<String,Long> missing = new LinkedHashMap<>();
    private final Map<String,CompletableFuture<Picture>> loading = new LinkedHashMap<>();
    private int writes;
    private boolean active;
    private boolean reportedModelFailure;
    private long peerGeneration = Appearance.remoteGeneration();
    private final Deque<Integer> free = new ArrayDeque<>();

    ItemIcons(String local) { this(local, new ItemIconStore()); }
    ItemIcons(String local, ItemIconStore store) {
        this.local = local;
        this.store = store;
        this.sources = new ItemSources(store,IO);
        this.models = Features.MODELS ? new ItemModels(local,new ItemModelStore(store),IO,sources) : null;
    }

    // Only the immutable identity -> appearance key calculation is reusable.
    // A hit still checks expiry, pending work and the current source stack.
    String offer(ItemIdentity item,Supplier<T> copy) throws IOException {
        if (!Features.ITEM_APPEARANCE) return "";
        String instance=System.getProperty("nexus.instanceId","");
        if (instance.isEmpty()) return "";
        Key key=lastKey;
        if (key==null || !item.equals(key.item) || !instance.equals(key.instance)) {
            String payload=item.payload().toString();
            key=new Key(item,instance,payload,ItemIconStore.key(local,instance,payload));
            if (payload.length()<=4096) lastKey=key;
        }
        return offer(key.payload,key.key,copy);
    }

    // Called while the original native stack is still available, before the inventory is cleared.
    synchronized String offer(String identity, Supplier<T> copy) {
        if (!Features.ITEM_APPEARANCE) return "";
        String instance = System.getProperty("nexus.instanceId", "");
        if (instance.isEmpty()) return "";
        return offer(identity,ItemIconStore.key(local,instance,identity),copy);
    }

    private synchronized String offer(String identity,String key,Supplier<T> copy) {
        if (baked.getOrDefault(key, Long.MIN_VALUE) > System.nanoTime() || pending.containsKey(key)) return key;
        if (pending.size() < 512) {
            // A mod can fail while cloning a stack's capabilities. The inventory transfer must still proceed.
            try { pending.put(key, new Pending<>(ItemIdentity.reference(identity),copy.get())); }
            catch (RuntimeException | LinkageError failure) { retry(key, failure); }
        }
        return key;
    }

    synchronized Tile lookup(String reference) {
        if (!Features.ICONS && !Features.NAMES) return null;
        String key=sources.lookup(reference);
        Tile tile = tiles.get(key);
        if (tile != null || key.isEmpty() || loading.containsKey(key) || loading.size() >= 256
                || missing.getOrDefault(key, Long.MIN_VALUE) > System.nanoTime()) return tile;
        String version = ItemIconStore.version(key);
        if (version.isEmpty() || local.equals(version)) return null;
        loading.put(key, CompletableFuture.supplyAsync(() -> {
            try { return store.read(key, Features.ICONS); }
            catch (IOException | RuntimeException unavailable) { return null; }
        }, IO));
        return null;
    }

    String label(String reference, String original) {
        if (!Features.NAMES) return "";
        String key=sources.lookup(reference);
        String version = ItemIconStore.version(key);
        if (version.isEmpty() || local.equals(version)) return "";
        Tile tile = lookup(key);
        return (tile == null || tile.name().isEmpty() ? original : tile.name()) + "(" + version + ")";
    }

    private static <V> V evict(Map<String,V> map) {
        return map.remove(map.keySet().iterator().next());
    }

    private synchronized boolean upload(Renderer<T> renderer) {
        var iterator = loading.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.getValue().isDone()) continue;
            String key = entry.getKey();
            Picture picture = entry.getValue().join();
            iterator.remove();
            if (picture != null) {
                int slot = !free.isEmpty() ? free.pop() : tiles.size() < LIMIT ? tiles.size() : evict(tiles).index();
                Tile tile = new Tile(slot, picture.name());
                try {
                    if (Features.ICONS) renderer.upload(tile, picture.rgba());
                    tiles.put(key, tile);
                    missing.remove(key);
                    return true;
                } catch (RuntimeException | LinkageError failure) {
                    report(failure);
                    // If an upload failed after eviction, the next free slot need not be the last.
                    tiles.clear();
                    free.clear();
                }
            }
            missing.put(key, System.nanoTime() + 500_000_000L);
            if (missing.size() > LIMIT) evict(missing);
        }
        return false;
    }

    private void bake(Renderer<T> renderer) {
        String key;
        Pending<T> pendingItem;
        synchronized (this) {
            if (pending.isEmpty() || writes >= 4) return;
            key = pending.keySet().iterator().next();
            pendingItem = pending.remove(key);
            baked.put(key, Long.MAX_VALUE);
            if (baked.size() > LIMIT) evict(baked);
        }
        // The original may be gone by the time the peer needs a world view. Export
        // both from this one copy; an unsupported model must not take the GUI down.
        Picture icon = null;
        ItemMesh.Snapshot model = null;
        try { if (Features.ICONS || Features.NAMES) icon = renderer.capture(pendingItem.stack()); }
        catch (RuntimeException | LinkageError failure) { retry(key, failure); }
        try { if (Features.MODELS) model = renderer.captureModel(pendingItem.stack()); }
        catch (RuntimeException | LinkageError unsupported) {
            if (!reportedModelFailure) {
                reportedModelFailure = true;
                NexusLog.WARNING.log("Unsupported static item model ("
                    + unsupported.getClass().getSimpleName() + ")");
            }
        }
        publish(key,pendingItem.reference(),icon,model);
    }

    private void publish(String key, String reference, Picture icon, ItemMesh.Snapshot model) {
        synchronized (this) { writes++; }
        IO.execute(() -> {
            try {
                boolean published=false;
                if (icon != null) try {
                    store.write(key,icon);
                    published=true;
                } catch (IOException | RuntimeException failure) { retry(key, failure); }
                if (Features.MODELS) try {
                    models.publish(key,model);
                    published |= model!=null;
                } catch (IOException | RuntimeException failure) { retry(key, failure); }
                // A model alone also needs a cold lookup from the stable envelope reference.
                if (published) store.index(reference,key);
            } catch (IOException | RuntimeException failure) {
                retry(key,failure);
            } finally { synchronized (this) { writes--; } }
        });
    }

    private synchronized void retry(String key, Throwable failure) {
        baked.put(key, System.nanoTime() + 5_000_000_000L);
        report(failure);
    }

    private static void report(Throwable failure) {
        NexusLog.WARNING.log("Item appearance unavailable: " + failure);
    }

    void frame(boolean inWorld, Renderer<T> renderer) {
        if (!Features.ITEM_APPEARANCE) return;
        if (!inWorld) {
            if (active) reset(renderer);
            active = false;
            return;
        }
        active = true;
        long generation = Appearance.remoteGeneration();
        if (peerGeneration != generation) {
            peerGeneration = generation;
            resetConsumer(renderer);
        }
        for (int i = 0; i < 32; i++) {
            String key = VisualExchange.pollUpdate();
            if (key == null) break;
            invalidate(key);
        }
        if (Features.MODELS) models.frame(renderer);
        if (Features.ICONS || Features.NAMES) {
            long deadline = System.nanoTime() + 2_000_000L;
            for (int i = 0; i < 8 && upload(renderer); i++) if (System.nanoTime() >= deadline) return;
        }
        bake(renderer);
    }

    private synchronized void invalidate(String key) {
        var future = loading.remove(key);
        if (future != null) future.cancel(false);
        missing.remove(key);
        Tile tile = tiles.remove(key);
        if (tile != null) free.push(tile.index());
        if (Features.MODELS) models.invalidate(key);
    }

    synchronized void reset(Renderer<T> renderer) {
        lastKey=null;
        pending.clear();
        baked.clear();
        resetConsumer(renderer);
    }

    private synchronized void resetConsumer(Renderer<T> renderer) {
        free.clear();
        sources.reset();
        for (var load : loading.values()) load.cancel(false);
        loading.clear();
        missing.clear();
        tiles.clear();
        reportedModelFailure = false;
        if (Features.MODELS) models.reset();
        renderer.release();
    }
}
