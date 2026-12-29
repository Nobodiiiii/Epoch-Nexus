package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntUnaryOperator;

/** Render-only interchange. Never used to reconstruct gameplay state or native NBT. */
public final class Appearance {
    static final int NATIVE_FORMAT = 6;
    public enum Layer { SOLID, CUTOUT, TRANSLUCENT }

    public static Layer layer(Mesh mesh,Face face,Layer fallback,boolean translucent,boolean cutout) {
        Layer declared=face.layer!=null ? face.layer : mesh.layer;
        if(declared==Layer.TRANSLUCENT || declared==Layer.CUTOUT) return declared;
        if(fallback!=null) return fallback;
        if(declared==Layer.SOLID) return cutout ? Layer.CUTOUT : Layer.SOLID;
        return translucent ? Layer.TRANSLUCENT : cutout ? Layer.CUTOUT : Layer.SOLID;
    }

    public static Layer layerHint(String state) {
        if(state==null || state.isEmpty()) return null;
        try { return PortalLayers.vanilla(SnbtFields.parse(state).get("Name")); }
        catch(IOException invalid) { return null; }
    }

    public static float diffuse(Mesh mesh,Face face) {
        if(mesh.bakedShade || Boolean.FALSE.equals(face.directionalShade) || diagonal(face)) return 1;
        float x=Math.abs(face.nx), y=Math.abs(face.ny), z=Math.abs(face.nz);
        if(y>=x && y>=z) return face.ny<0 ? .5f : 1;
        return z>=x ? .8f : .6f;
    }

    private static boolean diagonal(Face face) {
        // Cross models can carry a cardinal baked normal even though the plane is diagonal.
        if(Math.abs(face.ny)>=.0001f) return false;
        for(int axis=0;axis<3;axis++) {
            float first=face.vertices[axis];
            if(Math.abs(first-face.vertices[5+axis])<.0001f
                    && Math.abs(first-face.vertices[10+axis])<.0001f
                    && Math.abs(first-face.vertices[15+axis])<.0001f) return false;
        }
        return true;
    }

    static boolean flatLighting(Face face,int side,Layer layer) {
        return Boolean.FALSE.equals(face.ambientOcclusion) || side<0 && layer!=Layer.SOLID;
    }

    static boolean occludes(Mesh mesh,Layer hint,java.util.function.Function<Face,Layer> layers) {
        return mesh.occludes && hint==null && (mesh.faces.stream().allMatch(face->layers.apply(face)==Layer.SOLID)
                || solidSides(mesh,face->layers.apply(face)==Layer.SOLID)==63);
    }

    static int solidSides(Mesh mesh,java.util.function.Predicate<Face> opaque) {
        int covered=0;
        for(Face face:mesh.faces) {
            int side=boundary(face);
            if(side<0 || (covered & 1<<side)!=0 || !opaque.test(face)) continue;
            int corners=0;
            for(int i=0;i<4;i++) {
                int corner=0;
                boolean valid=true;
                for(int axis=0;axis<3;axis++) {
                    float coordinate=face.vertices[i*5+axis];
                    if(Math.abs(coordinate-1)<.0001f) corner|=1<<axis;
                    else if(Math.abs(coordinate)>=.0001f) valid=false;
                }
                if(valid) corners|=1<<corner;
            }
            if(Integer.bitCount(corners)==4) covered|=1<<side;
        }
        return covered;
    }

    /** Resolve material flags when exporting a mesh. */
    private static void resolveMaterials(String instance,String state,Mesh mesh) {
        Layer hint=layerHint(state);
        Map<String,PortalTexture> sprites=new HashMap<>();
        Set<String> checked=new HashSet<>();
        for(Face face:mesh.faces) {
            if(checked.add(face.texture)) {
                Path png=textureFile(instance,face.texture);
                if(png!=null && Files.isRegularFile(png)) try {
                    sprites.put(face.texture,new PortalTexture(bytes(Files.newInputStream(png)),null,false));
                } catch(IOException | RuntimeException invalid) { /* resolved when the image arrives */ }
            }
            PortalTexture sprite=sprites.get(face.texture);
            if(sprite!=null || hint!=null)
                face.layer=layer(mesh,face,hint,sprite!=null && sprite.translucent,sprite!=null && sprite.cutout);
        }
        mesh.occludes=occludes(mesh,hint,face->face.layer!=null ? face.layer : mesh.layer);
    }

    public static int shaded(Mesh mesh,Face face,long biomeColors) {
        int color=face.worldColor(biomeColors);
        float shade=diffuse(mesh,face);
        return ((int)((color>>16&255)*shade)<<16)|((int)((color>>8&255)*shade)<<8)|(int)((color&255)*shade);
    }
    private static final int TEXTURE_LIMIT=2048, STATE_LIMIT=4096;
    private static final String MISSING_PREFIX="00000000defaced0";
    private static volatile String resourceEpoch = UUID.randomUUID().toString();
    private static final java.util.concurrent.atomic.AtomicLong REMOTE_GENERATION=new java.util.concurrent.atomic.AtomicLong();
    public static final class Mesh {
        /** Set by the origin before publishing a native mesh. */
        int nativeFormat;
        String resourceEpoch;
        public List<Face> faces = new ArrayList<Face>();
        public boolean occludes;
        public boolean bakedShade;
        public Layer layer;
        public String stillTexture, flowTexture;
        public String fluid;
        public float fluidHeight;
        private transient List<List<Face>> visible;
        private transient int[] masks;
        private transient int tintMask = -1;
        private transient Boolean unresolved;

        boolean unresolvedTextures() {
            if(unresolved==null) {
                boolean missing=false;
                for(Face face:faces) missing|=isMissingTexture(face.texture);
                unresolved=missing;
            }
            return unresolved;
        }

        public int biomeTints() {
            if (tintMask < 0) {
                tintMask = 0;
                for (Face face : faces) tintMask |= face.biomeTint;
            }
            return tintMask;
        }

        /** A small per-mesh cache for repeated neighbor configurations on the render thread. */
        public List<Face> visibleFaces(int mask) {
            if (mask==0) return faces;
            if (visible==null) {
                visible=new ArrayList<>(Collections.nCopies(4, (List<Face>)null));
                masks=new int[]{-1,-1,-1,-1};
            }
            int slot=(mask^(mask>>>2)^(mask>>>4)) & 3;
            if (masks[slot]!=mask) {
                List<Face> selected = new ArrayList<>();
                for (Face face:faces) {
                    int side=boundary(face);
                    if (side<0 || (mask & (1<<side))==0) selected.add(face);
                }
                visible.set(slot,selected); masks[slot]=mask;
            }
            return visible.get(slot);
        }
    }
    public static final class Face {
        // Four vertices: x, y, z, u, v. UVs are relative to the exported sprite.
        public float[] vertices = new float[20];
        public String texture;
        public Layer layer;
        public int color = 0xffffff;
        public Integer tintIndex;
        public Boolean directionalShade;
        public Boolean ambientOcclusion;
        public int biomeTint;
        public int tintReference = 0xffffff;
        public float nx, ny, nz;
        private transient int boundary = -2;

        public int worldColor(long biomeColors) {
            if (biomeColors == 0 || (biomeTint & (AppearanceTint.GRASS | AppearanceTint.FOLIAGE)) == 0) return color;
            int target = (int)(biomeTint == AppearanceTint.GRASS ? biomeColors : biomeColors >>> 24) & 0xffffff;
            return AppearanceTint.recolor(color, tintReference, target);
        }
    }
    public interface Baker { Mesh bake(String state) throws Exception; }
    private static final Gson GSON = new Gson();
    private static final Set<String> requested = ConcurrentHashMap.newKeySet();
    private static final Map<String,Long> retryAfter = new ConcurrentHashMap<>();
    private static final Queue<String> pending = new ConcurrentLinkedQueue<String>();
    private static final java.util.regex.Pattern INSTANCE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final java.util.regex.Pattern TEXTURE_ID = java.util.regex.Pattern.compile("[a-f0-9]{64}");
    static final class Lru<K,V> extends LinkedHashMap<K,V> {
        private final int limit;
        Lru(int limit) { super(16,.75f,true); this.limit=limit; }
        @Override protected boolean removeEldestEntry(Map.Entry<K,V> eldest) { return size()>limit; }
    }
    private static final Map<String,SourceCache> renderCache=new Lru<>(128);
    private static final Map<String,Boolean> completed=new Lru<>(16384);
    private static final class SourceCache {
        final Map<String,RenderEntry> states=new Lru<>(STATE_LIMIT);
    }
    private static final class RenderEntry {
        volatile Mesh mesh;
        volatile long nextCheck;
    }
    private static final class ImageEntry {
        volatile long nextCheck;
        volatile ImageAsset asset;
    }
    /** Preserve source frame dimensions (including legacy defaults) for native
     * sprite tickers without retaining a decoded image in the exchange cache. */
    public static final class Animation {
        public final int width, height;
        public final boolean translucent, cutout;
        private final byte[] png, metadata;
        private Animation(PortalTexture sprite,byte[] png,byte[] metadata) {
            width=sprite.width; height=sprite.height;
            translucent=sprite.translucent; cutout=sprite.cutout;
            this.png=png; this.metadata=metadata;
        }
        public InputStream sheet() { return new ByteArrayInputStream(png); }
        public InputStream metadata() { return new ByteArrayInputStream(metadata); }
    }
    public static final class ImageAsset {
        private final byte[] still;
        public final Animation animation;
        ImageAsset(byte[] png,byte[] metadata,boolean legacy) {
            byte[] first=png;
            Animation sequence=null;
            if(metadata!=null) try {
                PortalTexture sprite=new PortalTexture(png,metadata,legacy);
                first=sprite.firstPng(png);
                if(sprite.animated()) sequence=new Animation(sprite,png,metadata);
            } catch(IOException|RuntimeException invalid) {
                NexusLog.WARNING.log("Invalid appearance animation: "+invalid);
            }
            still=first;
            animation=sequence;
        }
        public byte[] firstFrame() { return still; }
    }
    private static final Map<String,ImageEntry> textures=new Lru<>(TEXTURE_LIMIT);
    private static final Map<String, String> hashes = new ConcurrentHashMap<String, String>();
    private static volatile long polled;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Epoch Nexus appearances"); t.setDaemon(true); return t;
    });
    private Appearance() {}
    public static String instance() { return System.getProperty("nexus.instanceId", ""); }
    public static String key(String state) {
        String known = hashes.get(state); if (known != null) return known;
        String result=digest(state);
        if(hashes.size()<16384) hashes.put(state,result);
        return result;
    }
    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(); for (byte b : hash) out.append(String.format("%02x", b & 255));
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static Path directory(String instance) {
        if (instance == null || ".".equals(instance) || "..".equals(instance) || !INSTANCE_ID.matcher(instance).matches()) return null;
        Path root = MinecraftPaths.configuredRoot();
        return root == null ? null : root.resolve("nexus/cache/appearances").resolve(instance);
    }

    public static void request(Collection<String> states) {
        if (instance().isEmpty()) return;
        for (String state : states) enqueue(state);
    }

    /** Only the producer's cache is visible to the link. A block request is a state,
     * never a path. Baking stays on the owning render thread. */
    static byte[] serve(int kind, String id, int limit) throws IOException {
        Path dir = directory(instance());
        if (dir == null) return null;
        Path file;
        if (kind == VisualExchange.BLOCK || kind == VisualExchange.LIVE_BLOCK) {
            boolean ready;
            synchronized (completed) { ready = completed.containsKey(id); }
            if (!ready) {
                if (kind == VisualExchange.BLOCK) enqueue(id);
                return null;
            }
            file = dir.resolve(key(id) + ".json");
        } else {
            if (!TEXTURE_ID.matcher(id).matches()) return null;
            file = dir.resolve(id + (kind == VisualExchange.IMAGE ? ".png" : ".mcmeta"));
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > limit) return null;
        if (!dir.toRealPath().equals(dir)) throw new IOException("Redirected appearance cache");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(limit + 1);
            return data.length <= limit ? data : null;
        }
    }

    private static byte[] read(String source, int kind, String key) throws IOException {
        if (source.equals(instance())) return serve(kind, key, VisualExchange.limit(kind));
        return VisualExchange.fetch(source, kind, key);
    }

    private static void enqueue(String state) {
        synchronized(completed) { if(completed.get(state)!=null) return; }
        Long retry=retryAfter.get(state);
        if (retry!=null && System.currentTimeMillis()<retry) return;
        if (requested.size()<16384 && requested.add(state)) pending.add(state);
    }
    private static void failed(String state) {
        retryAfter.put(state,System.currentTimeMillis()+5000);
        requested.remove(state);
    }
    /** Called on the client render thread, including while the source simulation is frozen. */
    public static void tick(Baker baker) {
        long now = System.currentTimeMillis();
        if (now - polled > 1000) {
            polled = now;
            retryAfter.entrySet().removeIf(entry -> entry.getValue() <= now);
        }
        for (int n = 0; n < 4; n++) {
            String state = pending.poll(); if (state == null) break;
            try {
                Mesh mesh = baker.bake(state);
                if (mesh == null || mesh.faces.isEmpty() || mesh.faces.size() > 4096) { failed(state); continue; }
                Path dir = directory(instance()); if (dir == null) { failed(state); continue; }
                mesh.nativeFormat=NATIVE_FORMAT;
                mesh.resourceEpoch=resourceEpoch;
                String id = key(state);
                IO.execute(() -> {
                    try {
                        if(Objects.equals(mesh.resourceEpoch,resourceEpoch)) {
                            resolveMaterials(instance(),state,mesh);
                            write(dir.resolve(id + ".json"), GSON.toJson(mesh).getBytes(StandardCharsets.UTF_8));
                            synchronized(completed) {
                                if (!Objects.equals(mesh.resourceEpoch, resourceEpoch)) return;
                                completed.put(state,true);
                            }
                            requested.remove(state);
                            retryAfter.remove(state);
                        }
                    } catch (IOException error) { failed(state); NexusLog.WARNING.log("Appearance: " + error); }
                });
            } catch (Exception error) { failed(state); NexusLog.WARNING.log("Cannot bake appearance: " + error); }
        }
    }
    /** Resource bytes come from the source client's active resource manager, never the destination registry. */
    public static String texture(byte[] png) {
        return texture(instance(), png);
    }
    public static String texture(String instance, byte[] png) {
        return texture(instance,png,null,false);
    }
    public interface Resources { TextureData read(String path) throws IOException; }

    public static final class TextureData {
        final byte[] png, metadata;
        public TextureData(byte[] png,JsonObject animation) {
            this.png=png;
            if(animation==null) metadata=null;
            else {
                JsonObject wrapper=new JsonObject();
                wrapper.add("animation",animation);
                byte[] encoded=GSON.toJson(wrapper).getBytes(StandardCharsets.UTF_8);
                metadata=encoded.length<=262144 ? encoded : null;
            }
        }
    }

    public static JsonObject legacyAnimation(int width,int height,int time,boolean interpolate,int count,
                                             IntUnaryOperator index,IntUnaryOperator duration) {
        JsonObject animation=new JsonObject();
        if(width>0) animation.addProperty("width",width);
        if(height>0) animation.addProperty("height",height);
        animation.addProperty("frametime",time);
        animation.addProperty("interpolate",interpolate);
        if(count>0 && count<=65536) {
            JsonArray frames=new JsonArray();
            for(int i=0;i<count;i++) {
                JsonObject frame=new JsonObject();
                frame.addProperty("index",index.applyAsInt(i));
                frame.addProperty("time",duration.applyAsInt(i));
                frames.add(frame);
            }
            animation.add("frames",frames);
        }
        return animation;
    }

    /** Use resource-pack data including its .mcmeta sidecar. */
    public static String exportTexture(String instance,String path,boolean legacy,Resources resources) {
        try { return readTexture(instance,path,legacy,resources); }
        catch(IOException invalid) { return missingTexture(instance,path); }
    }

    static String readTexture(String instance,String path,boolean legacy,Resources resources) throws IOException {
        TextureData asset=resources.read(path);
        return texture(instance,asset.png,asset.metadata,legacy);
    }

    public static String missingTexture(String instance,String resource) {
        return MISSING_PREFIX+key("missing:"+instance+":"+resource).substring(MISSING_PREFIX.length());
    }

    public static boolean isMissingTexture(String texture) { return texture.startsWith(MISSING_PREFIX); }

    static String texture(String instance,byte[] png,byte[] metadata,boolean legacy) {
        String id;
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            StringBuilder hash = new StringBuilder();
            digest.update(png);
            if(metadata!=null) {
                digest.update((byte)(legacy ? 1 : 0));
                digest.update(metadata);
            }
            for (byte b : digest.digest()) hash.append(String.format("%02x", b & 255));
            id = hash.toString();
        } catch (Exception error) { throw new IllegalStateException(error); }
        Path dir = directory(instance);
        if (dir != null) IO.execute(() -> {
            try {
                Path file=dir.resolve(id+".png");
                if(!Files.exists(file)) {
                    if(metadata!=null) {
                        JsonObject wrapped=new JsonObject();
                        wrapped.addProperty("legacy",legacy);
                        wrapped.add("metadata",new JsonParser().parse(new String(metadata,StandardCharsets.UTF_8)));
                        write(dir.resolve(id+".mcmeta"),GSON.toJson(wrapped).getBytes(StandardCharsets.UTF_8));
                    }
                    write(file,png);
                }
            }
            catch (IOException error) { NexusLog.WARNING.log("Appearance texture: " + error); }
        });
        return id;
    }
    public static byte[] bytes(InputStream in) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = input.read(buffer)) != -1) {
                if (out.size() + n > 16 * 1024 * 1024) throw new IOException("Oversized appearance resource");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }
    public static Path textureFile(String instance, String texture) {
        Path dir = directory(instance);
        return dir == null || texture == null || !TEXTURE_ID.matcher(texture).matches() ? null : dir.resolve(texture + ".png");
    }
    public static byte[] image(String instance, String texture) {
        ImageAsset asset=asset(instance,texture);
        return asset==null ? null : asset.firstFrame();
    }

    public static ImageAsset asset(String instance,String texture) {
        if (instance == null || texture == null || isMissingTexture(texture)) return null;
        String id=instance+"/"+texture;
        ImageEntry entry;
        synchronized(textures) { entry=textures.computeIfAbsent(id,key->new ImageEntry()); }
        if(entry.asset!=null) return entry.asset;
        synchronized(entry) {
            if(System.currentTimeMillis()>=entry.nextCheck) {
                entry.nextCheck=Long.MAX_VALUE;
                IO.execute(() -> {
                    try {
                        byte[] png=read(instance,VisualExchange.IMAGE,texture);
                        if (png==null) return;
                        byte[] metadata=null;
                        boolean legacy=false;
                        byte[] sidecar=read(instance,VisualExchange.ANIMATION,texture);
                        if(sidecar!=null) try {
                            JsonObject data=new JsonParser().parse(new String(sidecar,StandardCharsets.UTF_8)).getAsJsonObject();
                            if(data.has("metadata")) {
                                legacy=data.get("legacy").getAsBoolean();
                                data=data.getAsJsonObject("metadata");
                            }
                            metadata=GSON.toJson(data).getBytes(StandardCharsets.UTF_8);
                        } catch(RuntimeException ignored) { /* PNG remains usable */ }
                        entry.asset=new ImageAsset(png,metadata,legacy);
                    } catch(IOException ignored) {
                        // Atomic export may arrive after this lookup.
                    } finally { entry.nextCheck=System.currentTimeMillis()+1000; }
                });
            }
        }
        return null;
    }

    static void retryTexture(String instance,String texture,ImageAsset invalid) {
        synchronized(textures) {
            ImageEntry entry=textures.get(instance+"/"+texture);
            if(entry!=null && entry.asset==invalid) {
                entry.nextCheck=System.currentTimeMillis()+1000;
                entry.asset=null;
            }
        }
    }
    private static volatile long generation;
    public static long generation() { return generation; }
    public static long remoteGeneration() { return REMOTE_GENERATION.get(); }
    public static void reload() {
        String token=UUID.randomUUID().toString();
        resourceEpoch=token;
        requested.clear(); retryAfter.clear(); pending.clear(); hashes.clear();
        synchronized(completed) { completed.clear(); }
        synchronized(renderCache) { renderCache.clear(); }
        synchronized(textures) { textures.clear(); }
        VisualExchange.reloaded();
        generation++;
    }

    static void peerChanged() {
        synchronized(renderCache) { renderCache.clear(); }
        synchronized(textures) { textures.clear(); }
        REMOTE_GENERATION.incrementAndGet();
        generation++;
    }

    /** No filesystem or socket I/O on a render lookup. */
    public static Mesh get(String instance, String state) {
        return lookup(instance, state, false);
    }

    /** Live material capture is already scheduled by its owner. */
    public static Mesh live(String instance,String state) {
        Mesh mesh=lookup(instance,state,true);
        return mesh==null || mesh.unresolvedTextures() ? null : mesh;
    }

    private static Mesh lookup(String instance, String state, boolean live) {
        if (instance == null || instance.isEmpty() || state == null || state.isEmpty()) return null;
        SourceCache source;
        synchronized (renderCache) {
            source = renderCache.get(instance);
            if (source == null) {
                if (!VisualExchange.online(instance) && !instance.equals(instance())) return null;
                source = new SourceCache();
                renderCache.put(instance,source);
            }
        }
        RenderEntry entry;
        synchronized (source) {
            entry = source.states.computeIfAbsent(state, value -> new RenderEntry());
        }
        Mesh cached = entry.mesh;
        if (cached != null && !cached.unresolvedTextures()) return cached;
        if (System.currentTimeMillis() >= entry.nextCheck) {
            synchronized (entry) {
                if (System.currentTimeMillis() >= entry.nextCheck) {
                    entry.nextCheck = Long.MAX_VALUE;
                    IO.execute(() -> load(instance, state, entry, live));
                }
            }
        }
        return cached;
    }

    private static void load(String instance, String state, RenderEntry entry, boolean live) {
        try {
            byte[] data = read(instance, live ? VisualExchange.LIVE_BLOCK : VisualExchange.BLOCK, state);
            if (data == null) return;
            Mesh result = GSON.fromJson(new String(data, StandardCharsets.UTF_8), Mesh.class);
            if (result != null && result.nativeFormat == NATIVE_FORMAT) {
                validate(result);
                entry.mesh = result;
            }
        } catch (IOException | RuntimeException failure) {
            NexusLog.WARNING.log("Appearance read: " + failure);
        } finally {
            entry.nextCheck = System.currentTimeMillis() + (entry.mesh == null ? (live ? 50 : 250) : 3000);
        }
    }

    public static void validate(Mesh mesh) throws IOException {
        if (mesh == null || mesh.faces == null || mesh.faces.isEmpty() || mesh.faces.size() > 4096) throw new IOException("Invalid mesh");
        for (Face f : mesh.faces) {
            if (f == null || f.vertices == null || f.vertices.length != 20 || f.texture == null || !f.texture.matches("[a-f0-9]{64}")) throw new IOException("Invalid face");
            for (float v : f.vertices) if (!Float.isFinite(v) || Math.abs(v) > 64) throw new IOException("Invalid vertex");
            if (!Float.isFinite(f.nx) || !Float.isFinite(f.ny) || !Float.isFinite(f.nz)) throw new IOException("Invalid normal");
        }
    }
    /** Native direction order: down, up, north, south, west, east. */
    public static int boundary(Face face) {
        if (face.boundary != -2) return face.boundary;
        for (int side=0;side<6;side++) {
            int axis=side<2?1:side<4?2:0; float plane=(side&1)==0?0:1;
            boolean on=true; for(int i=0;i<4;i++)if(Math.abs(face.vertices[i*5+axis]-plane)>.0001f)on=false;
            if(on)return face.boundary = side;
        }return face.boundary = -1;
    }
    static void write(Path file, byte[] data) throws IOException {
        if (!com.nobodiiiii.nexus.runtime.AtomicFiles.resolve(file.getParent()).equals(file.getParent()))
            throw new IOException("Redirected appearance cache");
        Files.createDirectories(file.getParent()); Path tmp = Files.createTempFile(file.getParent(), "appearance-", ".tmp");
        try {
            Files.write(tmp, data);
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
}
