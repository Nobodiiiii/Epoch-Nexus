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
    private static volatile String resourceEpoch;
    private static final java.util.concurrent.atomic.AtomicLong REMOTE_GENERATION=new java.util.concurrent.atomic.AtomicLong();
    public static final class Mesh {
        /** Set on persisted native meshes. Offline models live only in memory. */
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
        final Path directory;
        final Map<String,RenderEntry> states=new Lru<>(STATE_LIMIT);
        volatile long nextEpochCheck;
        volatile String epoch;
        SourceCache(Path directory) { this.directory = directory; }
    }
    private static final class RenderEntry {
        final Path file;
        volatile Mesh mesh;
        volatile long nextCheck;
        String partialHash;
        RenderEntry(Path file) { this.file = file; }
    }
    private static final class ImageEntry {
        volatile long nextCheck;
        volatile ImageAsset asset;
    }
    static final class ImageAsset {
        final byte[] png, metadata;
        final boolean legacy;
        private volatile byte[] still;
        ImageAsset(byte[] png,byte[] metadata,boolean legacy) {
            this.png=png; this.metadata=metadata; this.legacy=legacy;
        }
        PortalTexture sprite() throws IOException { return new PortalTexture(png,metadata,legacy); }
        byte[] firstFrame() {
            if(metadata==null) return png;
            if(still==null) try { still=sprite().firstPng(png); }
            catch(IOException|RuntimeException invalid) { still=png; }
            return still;
        }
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
        Path root = MinecraftPaths.configuredRoot();
        if (root == null || instance == null || !INSTANCE_ID.matcher(instance).matches()) return null;
        return root.resolve("nexus/appearances").resolve(instance);
    }
    static Path auxiliary(String instance,String name) {
        Path root=directory(instance);
        return root==null ? null : root.resolve(name);
    }

    static void publishAuxiliary(String name,String json) {
        Path path=auxiliary(instance(),name);
        if(path!=null) IO.execute(() -> {
            try { write(path,json.getBytes(StandardCharsets.UTF_8)); }
            catch(IOException failure) { System.err.println("Epoch Nexus appearance metadata: "+failure); }
        });
    }
    public static void request(Collection<String> states) {
        if (directory(instance()) == null) return;
        for (String state : states) enqueue(state,false);
    }
    private static void enqueue(String state,boolean explicit) {
        if(!explicit) synchronized(completed) { if(completed.get(state)!=null) return; }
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
            Path own = directory(instance());
            if (own != null) IO.execute(() -> {
                Path inbox = own.resolve("requests");
                if (!Files.isDirectory(inbox)) return;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(inbox, "*.request")) {
                    int count = 0;
                    for (Path file : files) {
                        if (++count > 64) break;
                        if (Files.size(file) <= 65536) {
                            String state = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                            enqueue(state,true);
                        }
                        Files.deleteIfExists(file);
                    }
                } catch (IOException error) { System.err.println("Epoch Nexus appearance requests: " + error); }
            });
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
                            synchronized(completed) { completed.put(state,true); }
                            requested.remove(state);
                            retryAfter.remove(state);
                        }
                    } catch (IOException error) { failed(state); System.err.println("Epoch Nexus appearance: " + error); }
                });
            } catch (Exception error) { failed(state); System.err.println("Epoch Nexus cannot bake appearance: " + error); }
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
            catch (IOException error) { System.err.println("Epoch Nexus appearance texture: " + error); }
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

    static ImageAsset asset(String instance,String texture) {
        Path file=textureFile(instance,texture);
        if(file==null) return null;
        String id=instance+"/"+texture;
        ImageEntry entry;
        synchronized(textures) { entry=textures.computeIfAbsent(id,key->new ImageEntry()); }
        if(entry.asset!=null) return entry.asset;
        synchronized(entry) {
            if(System.currentTimeMillis()>=entry.nextCheck) {
                entry.nextCheck=Long.MAX_VALUE;
                IO.execute(() -> {
                    try {
                        if(!Files.isRegularFile(file) || Files.size(file)>16*1024*1024) return;
                        byte[] png=Files.readAllBytes(file), metadata=null;
                        boolean legacy=false;
                        Path sidecar=file.resolveSibling(texture+".mcmeta");
                        if(Files.isRegularFile(sidecar) && Files.size(sidecar)<=524288) try {
                            JsonObject data=new JsonParser().parse(new String(Files.readAllBytes(sidecar),StandardCharsets.UTF_8)).getAsJsonObject();
                            if(data.has("metadata")) {
                                legacy=data.get("legacy").getAsBoolean();
                                data=data.getAsJsonObject("metadata");
                            }
                            metadata=GSON.toJson(data).getBytes(StandardCharsets.UTF_8);
                        } catch(RuntimeException ignored) { /* PNG remains usable */ }
                        ImageAsset loaded=new ImageAsset(png,metadata,legacy);
                        if(metadata!=null) loaded.firstFrame();
                        entry.asset=loaded;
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
    static long remoteGeneration() { return REMOTE_GENERATION.get(); }
    public static void reload() {
        String token=UUID.randomUUID().toString();
        resourceEpoch=token;
        requested.clear(); retryAfter.clear(); pending.clear(); hashes.clear();
        synchronized(completed) { completed.clear(); }
        synchronized(renderCache) { renderCache.clear(); }
        synchronized(textures) { textures.clear(); }
        publishAuxiliary("generation",token);
        generation++;
    }

    private static SourceCache source(String instance) {
        synchronized(renderCache) {
            SourceCache source=renderCache.get(instance);
            if(source!=null) return source;
            Path directory=directory(instance);
            if(directory==null) return null;
            source=new SourceCache(directory);
            renderCache.put(instance,source);
            return source;
        }
    }

    static void poll(String instance) {
        SourceCache source=source(instance);
        if(source!=null) poll(instance,source);
    }

    private static void poll(String instance,SourceCache source) {
        long now=System.currentTimeMillis();
        if(now<source.nextEpochCheck) return;
        synchronized(source) {
            if(now<source.nextEpochCheck) return;
            source.nextEpochCheck=Long.MAX_VALUE;
        }
        IO.execute(() -> {
            try {
                Path file=source.directory.resolve("generation");
                if(!Files.isRegularFile(file) || Files.size(file)>128) return;
                String epoch=new String(Files.readAllBytes(file),StandardCharsets.UTF_8).trim();
                if(!epoch.matches("[A-Za-z0-9_-]{1,64}") || epoch.equals(source.epoch)) return;
                synchronized(source) { source.states.clear(); source.epoch=epoch; }
                synchronized(textures) { textures.keySet().removeIf(id->id.startsWith(instance+"/")); }
                REMOTE_GENERATION.incrementAndGet();
            } catch(IOException ignored) { /* Try again on the next poll. */ }
            finally { source.nextEpochCheck=System.currentTimeMillis()+750; }
        });
    }
    /** No disk access on the render path; missing exports are retried as the source finishes baking. */
    public static Mesh get(String instance, String state) {
        return get(instance,state,true);
    }
    static Mesh get(String instance, String state, boolean allowOfflineModel) {
        if (instance == null || instance.isEmpty() || state == null || state.isEmpty()) return null;
        SourceCache source=source(instance);
        if(source==null) return null;
        poll(instance,source);
        RenderEntry entry;
        synchronized(source) {
            entry=source.states.computeIfAbsent(state,value->new RenderEntry(source.directory.resolve(key(value)+".json")));
        }
        // The normal render path is two map lookups and a volatile read: no hashing,
        // regex compilation, filesystem paths, futures or temporary compound keys.
        Mesh mesh = entry.mesh;
        boolean nativeMesh=mesh!=null && mesh.nativeFormat==NATIVE_FORMAT;
        if(nativeMesh && !mesh.unresolvedTextures()) return mesh;
        if (System.currentTimeMillis() >= entry.nextCheck) {
            synchronized (entry) {
                if (System.currentTimeMillis() >= entry.nextCheck) {
                    entry.nextCheck = Long.MAX_VALUE;
                    final RenderEntry pendingEntry = entry;
                    IO.execute(() -> load(instance, state, source, pendingEntry));
                }
            }
        }
        return nativeMesh || allowOfflineModel ? mesh : null;
    }
    private static void load(String instance,String state,SourceCache source,RenderEntry entry) {
        try {
            Path file = entry.file;
            if (Files.isRegularFile(file) && Files.size(file) <= 2 * 1024 * 1024) {
                try {
                    String json=new String(Files.readAllBytes(file),StandardCharsets.UTF_8);
                    Mesh result=GSON.fromJson(json,Mesh.class);
                    if (result != null && result.nativeFormat == NATIVE_FORMAT && Objects.equals(result.resourceEpoch,source.epoch)) {
                        validate(result);
                        if(!result.unresolvedTextures()) {
                            entry.mesh=result;
                            entry.partialHash=null;
                            return;
                        }
                        updatePartial(entry,result,json);
                    }
                } catch (IOException | RuntimeException obsolete) {
                    // A damaged or incompatible export can be replaced by the owning adapter too.
                }
            }
            if (state.length() <= 65536)
                write(file.getParent().resolve("requests").resolve(key(state) + ".request"), state.getBytes(StandardCharsets.UTF_8));
            if (entry.mesh==null || entry.mesh.nativeFormat!=NATIVE_FORMAT && entry.mesh.unresolvedTextures()) {
                Mesh offline=SourceAppearance.load(instance,state);
                if (offline!=null) {
                    validate(offline);
                    updatePartial(entry,offline,GSON.toJson(offline));
                }
            }
        } catch (Exception ignored) { /* retain fallback/previous model while source is unavailable */ }
        finally { entry.nextCheck = System.currentTimeMillis() + 3000; }
    }
    private static void updatePartial(RenderEntry entry,Mesh mesh,String json) {
        String hash=mesh.unresolvedTextures() ? digest(json) : null;
        if(hash==null || !hash.equals(entry.partialHash)) {
            entry.partialHash=hash;
            entry.mesh=mesh;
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
        Files.createDirectories(file.getParent()); Path tmp = Files.createTempFile(file.getParent(), "appearance-", ".tmp");
        try {
            Files.write(tmp, data);
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
}
