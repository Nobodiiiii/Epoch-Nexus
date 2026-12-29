package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.nobodiiiii.nexus.bridge.ItemMesh.*;
import com.nobodiiiii.nexus.bridge.ItemModelStore;
import com.nobodiiiii.nexus.bridge.NexusLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;

/** Consumer cache. Only frame() allocates GPU slots, before any item vertices are queued. */
final class ItemModels {
    static final int PAGE_SIZE = 512, PAGES = 32; // 32 MiB RGBA8, no mip chain.
    private static final int CACHE_BYTES = 16 * 1024 * 1024;
    private static final long RETRY = 1_000_000_000L;

    interface Atlas {
        void uploadSprite(int page, int x, int y, Sprite pixels);
    }

    enum Layer { SOLID, CUTOUT, TRANSLUCENT }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private record Material(ByteBuffer digest, Layer layer, Sprite sprite) {
        static Material of(Sprite sprite) {
            MessageDigest hash = ItemModels.digest();
            hash.update((byte)sprite.width());
            hash.update((byte)sprite.height());
            byte[] data = sprite.rgba();
            Layer layer = Layer.SOLID;
            for (int i=3; i<data.length; i+=4) {
                if (data[i] == -1) continue;
                if (data[i] != 0) { layer = Layer.TRANSLUCENT; break; }
                layer = Layer.CUTOUT;
            }
            return new Material(ByteBuffer.wrap(hash.digest(data)),layer,sprite);
        }
    }

    private record Load(ItemMesh mesh, Material[] materials) {}

    private static final class Page {
        final BitSet used = new BitSet();
        int edge;
        int free(int size) {
            if (used.isEmpty()) edge = size;
            if (edge != size) return -1;
            int next = used.nextClearBit(0);
            return next < (PAGE_SIZE/edge)*(PAGE_SIZE/edge) ? next : -1;
        }
    }

    static final class Slot {
        final int page, index, x, y, width, height;
        final Layer layer;
        private final ByteBuffer digest;
        private int references;

        Slot(int page, int index, int edge, Material material) {
            this.page = page;
            this.index = index;
            x = index % (PAGE_SIZE/edge) * edge;
            y = index / (PAGE_SIZE/edge) * edge;
            width = material.sprite.width();
            height = material.sprite.height();
            digest = material.digest;
            layer = material.layer;
        }

        // Nearest filtering. Keep edge-on faces (constant U/V) inside the sprite.
        float u(float local) { return (x + Math.max(.01f,Math.min(width-.01f,local*width))) / PAGE_SIZE; }
        float v(float local) { return (y + Math.max(.01f,Math.min(height-.01f,local*height))) / PAGE_SIZE; }
        int batch() { return layer.ordinal()*PAGES + page; }
    }

    static final class View {
        final ItemMesh mesh;
        final Slot[] slots;
        private final int bytes;
        // The version-specific baked wrapper has the same lifetime as its geometry.
        Object nativeModel;

        View(Load load, Slot[] slots) {
            mesh = load.mesh;
            this.slots = slots;
            // Allow for arrays, object headers, native transform objects and cache entries.
            bytes = 3072 + mesh.faces.length * 192 + slots.length * 256;
            Arrays.sort(mesh.faces,Comparator.comparingInt(face -> slots[face.sprite].batch()));
        }
    }

    private final String local;
    private final ItemModelStore store;
    private final ItemSources sources;
    private final Executor executor;
    private final Map<String,View> views = new LinkedHashMap<>(64,.75f,true);
    private final Map<String,Long> missing = new LinkedHashMap<>();
    private final Map<String,CompletableFuture<Load>> loading = new LinkedHashMap<>();
    private final Map<ByteBuffer,Slot> textures = new HashMap<>();
    private final Page[] pages;
    private final int budget;
    private int bytes;

    ItemModels(String local, ItemModelStore store, Executor executor) {
        this(local,store,executor,CACHE_BYTES,PAGES);
    }

    ItemModels(String local, ItemModelStore store, Executor executor, int budget, int pageCount) {
        this(local,store,executor,budget,pageCount,null);
    }

    ItemModels(String local, ItemModelStore store, Executor executor, ItemSources sources) {
        this(local,store,executor,CACHE_BYTES,PAGES,sources);
    }

    private ItemModels(String local, ItemModelStore store, Executor executor, int budget, int pageCount, ItemSources sources) {
        this.local = local;
        this.store = store;
        this.sources = sources;
        this.executor = executor;
        this.budget = budget;
        this.pages = new Page[pageCount];
        Arrays.setAll(pages,i -> new Page());
    }

    void publish(String key, Snapshot snapshot) throws IOException { store.write(key,snapshot); }

    // The override resolver runs for the GUI too. It must never trigger a mesh read.
    synchronized View peek(String key) { return views.get(sources==null ? key : sources.peek(key)); }

    synchronized View lookup(String reference) {
        String key=sources==null ? reference : sources.lookup(reference);
        View cached = views.get(key);
        if (key.isEmpty() || cached != null || loading.size() >= 4
                || loading.containsKey(key) || System.nanoTime() < missing.getOrDefault(key,Long.MIN_VALUE)) return cached;
        String source = ItemIconStore.version(key);
        if (source.isEmpty() || source.equals(local)) return null;
        loading.put(key,CompletableFuture.supplyAsync(() -> read(key), executor));
        return null;
    }

    private Load read(String key) {
        try {
            byte[] data = store.encoded(key);
            if (data == null) return null;
            Snapshot snapshot = ItemModelStore.decode(data);
            if (snapshot == null) return null;
            Material[] materials = new Material[snapshot.sprites().length];
            Arrays.setAll(materials,i -> Material.of(snapshot.sprites()[i]));
            return new Load(snapshot.mesh(),materials);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    synchronized void frame(Atlas atlas) {
        long end = System.nanoTime()+1_000_000L;
        var entries = loading.entrySet().iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            if (!entry.getValue().isDone()) continue;
            String key = entry.getKey();
            Load load = entry.getValue().join();
            entries.remove();
            if (load == null || !upload(key,load,atlas)) {
                missing.put(key,System.nanoTime()+RETRY);
                if (missing.size()>4096) missing.remove(missing.keySet().iterator().next());
            } else missing.remove(key);
            if (System.nanoTime() >= end) break;
        }
    }

    synchronized void invalidate(String key) {
        var future = loading.remove(key);
        if (future != null) future.cancel(false);
        missing.remove(key);
        remove(key);
    }

    private boolean upload(String key, Load load, Atlas atlas) {
        Slot[] slots = new Slot[load.materials.length];
        boolean retained = false;
        try {
            for (int i=0; i<slots.length; i++) {
                Material material = load.materials[i];
                Slot slot = textures.get(material.digest);
                if (slot == null) {
                    while ((slot = allocate(material)) == null) if (!evict()) return false;
                    atlas.uploadSprite(slot.page,slot.x,slot.y,material.sprite);
                    pages[slot.page].used.set(slot.index);
                    textures.put(slot.digest,slot);
                }
                slot.references++;
                slots[i] = slot;
            }
            View view = new View(load,slots);
            while (bytes + view.bytes > budget) if (!evict()) return false;
            views.put(key,view);
            bytes += view.bytes;
            retained = true;
            return true;
        } catch (RuntimeException | LinkageError failure) {
            NexusLog.WARNING.log("Item mesh upload failed: " + failure);
            return false;
        } finally {
            if (!retained) release(slots);
        }
    }

    private Slot allocate(Material material) {
        int edge = 16;
        while (edge < Math.max(material.sprite.width(),material.sprite.height())) edge *= 2;
        for (int page=0; page<pages.length; page++) {
            int index = pages[page].free(edge);
            if (index >= 0) return new Slot(page,index,edge,material);
        }
        return null;
    }

    private void release(Slot[] slots) {
        for (Slot slot : slots) if (slot != null && --slot.references == 0) {
            pages[slot.page].used.clear(slot.index);
            textures.remove(slot.digest);
        }
    }

    private boolean evict() {
        if (views.isEmpty()) return false;
        remove(views.keySet().iterator().next());
        return true;
    }

    private void remove(String key) {
        View old = views.remove(key);
        if (old == null) return;
        bytes -= old.bytes;
        release(old.slots);
    }

    synchronized void reset() {
        views.clear();
        for (var load : loading.values()) load.cancel(false);
        loading.clear();
        missing.clear();
        textures.clear();
        for (Page page : pages) page.used.clear();
        bytes = 0;
    }
}
