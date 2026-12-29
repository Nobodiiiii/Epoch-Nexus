package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.BlockBoxMounts;

import com.google.gson.Gson;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.bridge.TerrainSession.Projection;
import com.nobodiiiii.nexus.bridge.TerrainSession.Resident;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.storage.LevelResource;

/** Native load/save bridge. For the integrated server. */
public final class StreamingWorld {
    public static <T> void prepareSpawnTicket(net.minecraft.server.level.ServerChunkCache cache,
                                             net.minecraft.server.level.TicketType<T> type,
                                             ChunkPos pos, int radius, T key) {
        if (!WorldAccess.zoneOpening()) cache.addRegionTicket(type, pos, radius, key);
    }

    public static boolean spawnReady(int generated, int expected, MinecraftServer server) {
        return ZoneTicketManager.spawnReady(generated, expected, server);
    }

    static final String PROJECTION = "NexusTerrainProjection";
    private static final int MAX_PROJECTION_CHARS = 4 * 1024 * 1024;
    private static final Gson JSON = new Gson();
    private static final Map<ServerLevel, Context> WORLDS = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final int MAX_LOADED = TerrainSession.MAX_LOADED;

    private static Projection initialProjection(String worldId) throws IOException {
        Projection projection = new Projection(); projection.worldId = worldId;
        projection.format = ProjectionCache.stamp(Nexus.class);
        return projection;
    }
    private static Projection savedProjection(Context context, Projection live, ChunkKey key) throws IOException {
        Projection saved = new Projection(); saved.worldId = live.worldId; saved.revision = live.revision;
        saved.residual = live.residual; saved.format = live.format;
        saved.cacheStamp = live.cacheStamp;
        if (context.changed.contains(key) || (context.writes != null && context.writes.isPending(key))) saved.cacheStamp = null;
        else if (context.writes != null) saved.cacheStamp = live.format;
        return saved;
    }

    // Native NBT strings use modified UTF with a 16-bit byte count. A single
    // column's biome residual can exceed it even at the normal world height.
    private static void writeProjection(CompoundTag tag, Projection projection) throws IOException {
        String json = JSON.toJson(projection);
        if (json.length() > MAX_PROJECTION_CHARS) throw new IOException("Oversized chunk projection");
        var parts = NbtStringParts.split(json);
        if (parts.size() == 1) tag.putString(PROJECTION, json);
        else {
            var list = new ListTag();
            for (String part : parts) list.add(net.minecraft.nbt.StringTag.valueOf(part));
            tag.put(PROJECTION, list);
        }
    }

    private static Projection readProjection(CompoundTag tag) throws IOException {
        if (!tag.contains(PROJECTION)) return null;
        String text;
        if (tag.contains(PROJECTION, Tag.TAG_STRING)) {
            text = tag.getString(PROJECTION);
            if (text.isEmpty()) return null; // Forge can replace an oversized string with an empty one.
        } else {
            var parts = tag.getList(PROJECTION, Tag.TAG_STRING);
            if (parts.isEmpty()) throw new IOException("Invalid chunk projection parts");
            var joined = new StringBuilder();
            for (int i=0; i<parts.size(); i++) {
                String part = parts.getString(i);
                if (part.length() > MAX_PROJECTION_CHARS - joined.length()) throw new IOException("Oversized chunk projection");
                joined.append(part);
            }
            text = joined.toString();
        }
        if (text.length() > MAX_PROJECTION_CHARS) throw new IOException("Oversized chunk projection");
        var saved = JSON.fromJson(text, Projection.class);
        if (saved == null) throw new IOException("Invalid chunk projection");
        return saved;
    }

    private static boolean reusable(Context context, Projection projection, long revision, CompoundTag terrain) throws IOException {
        return projection != null && ProjectionCache.reusable(projection.worldId, context.binding.worldId,
                projection.revision, revision, projection.cacheStamp, ProjectionCache.stamp(Nexus.class))
                && !TerrainTransfer.cachedBlockEntitiesRequireValidation(terrain);
    }

    static final class LoadFailure extends RuntimeException {
        LoadFailure(Throwable cause) { super("Epoch Nexus refused unsafe terrain loading", cause); }
    }
    private static final class Context extends TerrainSession<LevelChunk> {
        final ServerLevel level;
        final Path world;
        final WorldBinding binding;
        WorldSession session;
        volatile WorldObjects objects;
        final NativeArrowAnchors.Deferred deferredAnchors=new NativeArrowAnchors.Deferred();
        final Set<ChunkKey> invalidPrivateCache = ConcurrentHashMap.newKeySet();
        final Set<ChunkKey> pendingPoiRepair = ConcurrentHashMap.newKeySet();
        final ForgeWorldAdapter adapter = new ForgeWorldAdapter();
        final NativeTerrainWitness witness=new NativeTerrainWitness();
        Path restart;
        net.minecraft.server.level.ServerPlayer player;
        final String instance;
        StreamCheckpoint imported;
        long saveWarningAt;
        String lastSaveError = "";
        boolean applying;
        long ticks, nativeCacheHits, terrainConversions;

        ZoneTicketManager zoneTickets;
        ZoneColumnTransition.Basis zoneSeal, zonePrepared;
        String zoneMirrorScope;
        com.google.gson.JsonObject reopenedZone;
        boolean reopenedZoneClimateBound;

        Context(ServerLevel level) throws Exception {
            try {
            this.level = level; world = level.getServer().getWorldPath(LevelResource.ROOT).toRealPath();
            instance = System.getProperty("nexus.instanceId");
            boolean joining = AutoRuntime.managed();
            if (joining) {
                var projection = WorldAccess.zoneProjection();
                if (projection == null) throw new IOException("Managed client has no authorized projection");
                binding = projection.bindingFor(world);
            } else binding = WorldBinding.open(world, Nexus.VERSION, instance);
            session = WorldSession.open(Paths.get(binding.authority), instance, joining);
            store = openStore();
            objects=new WorldObjects(store);
            try {
                WorldSession.Startup startup = session.initialize(binding, store, saves, instance, joining);
                restart = startup.restart;
                if (startup.writer != null) becomeWriter(startup.writer);
            } catch (Exception error) { session.close(); throw error; }
            if (!joining && restart == null && store.scopeId() == null) store.define(NativeWorldProfile.capture(level),binding);
            ZoneMountSpec zone = WorldAccess.zoneProjection();
            if (zone != null) {
                if (!world.equals(zone.save)) throw new IOException("本机没有打开登记的时区投影");
                var views = new com.nobodiiiii.nexus.zone.ZoneViewChannel(openWorldService(),
                    System.getProperty("nexus.sessionId"), instance);
                zoneTickets = ZoneTicketManager.install(level, zone.bounds, true, false, views);
                zoneTickets.drops = ModernDrops.columns(level, Paths.get(binding.authority), zone.scope, zone.scopeEpoch, true,
                    AutoRuntime.remote().settings().get("hostVersion").getAsString());
            } else if (reopenedZone != null && !reopenedZone.get("state").getAsString().equals("CREATING")) {
                int x = reopenedZone.get("minChunkX").getAsInt(), z = reopenedZone.get("minChunkZ").getAsInt();
                ChunkKey column = new ChunkKey(x, z);
                zoneSeal = new ZoneColumnTransition.Basis(column, store.revision(column));
                zoneMirrorScope = "zone:" + reopenedZone.get("zoneId").getAsString();
                zoneTickets = ZoneTicketManager.install(level, com.nobodiiiii.nexus.zone.ZoneBounds.registered(reopenedZone, level.getMinBuildHeight(), level.getMaxBuildHeight()), false, true, null);
                zoneTickets.drops = ModernDrops.columns(level, Paths.get(binding.authority), zoneMirrorScope,
                    reopenedZone.get("scopeEpoch").getAsLong(), false, reopenedZone.get("targetVersion").getAsString());
                WorldAccess.zoneBoundaryBlocked(true);
            }
            AutoRuntime.bindWorld(binding);
            } catch (Exception error) {
                if (zoneTickets != null) try { zoneTickets.close(); } catch (RuntimeException closing) { error.addSuppressed(closing); }
                reads.close();
                try { saves.close(); } catch (IOException closing) { error.addSuppressed(closing); }
                if (session != null) try { session.close(); } catch (IOException closing) { error.addSuppressed(closing); }
                throw error;
            }
        }

        Context(ServerLevel level, Context primary) throws Exception {
            this.level=level; world=primary.world; binding=primary.binding; instance=primary.instance;
            store = openStore(primary.store.scopeId());
            objects=new WorldObjects(store);
            if (primary.writes!=null && WorldAccess.zoneProjection()==null) becomeWriter(primary.lease);
        }

        boolean primary() { return session!=null; }

        private WorldService openWorldService() {
            // Reconnecting can replace the remote lease for the same world.
            // Resolve the service at the point of use.
            return WorldService.open(Paths.get(binding.authority), binding.worldId);
        }

        private ChunkStore openStore() throws IOException {
            ZoneMountSpec zone = WorldAccess.zoneProjection();
            if (zone != null) return openStore(zone.scope);
            if (!AutoRuntime.managed()) {
                var service = openWorldService();
                var catalog = service.callZone("zoneStatus", new com.google.gson.JsonObject(), UUID.randomUUID()).getAsJsonObject();
                for (var entry : catalog.getAsJsonArray("zones")) {
                    var candidate = entry.getAsJsonObject();
                    if (candidate.get("state").getAsString().equals("ARCHIVED")) continue;
                    reopenedZone = candidate;
                    service.enableZoneReads();
                    return openStore("main");
                }
            }
            return openStore(null);
        }

        private ChunkStore openStore(String scope) throws IOException {
            Path authority = Paths.get(binding.authority);
            String dimension = level.dimension().location().toString();
            return scope == null ? saves.openStore(authority, binding.worldId, dimension, level.getMinSection(), level.getMaxSection())
                : saves.openStore(authority, binding.worldId, dimension, level.getMinSection(), level.getMaxSection(), scope, instance);
        }

        @Override protected boolean matchesImportedTerrain(ChunkKey key,Resident<LevelChunk> resident) {
            return ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN && witness.unchanged(key,resident.chunk,resident.projection);
        }

        @Override public void saveFailed(Exception error) {
            String detail = error.toString();
            long now = System.currentTimeMillis();
            try {
                Nexus.bridge().diagnostics.put("lastSharedSaveError", detail);
                Nexus.bridge().diagnostics.put("lastSharedSaveErrorAt", now);
            } catch (RuntimeException ignored) {}
            if (detail.equals(lastSaveError) && now - saveWarningAt < 30000) return;
            lastSaveError = detail; saveWarningAt = now;
            NexusLog.ERROR.log("Shared save failed; a later save can retry",error);
            if (player != null) {
                String message = "Nexus：共享保存失败，稍后保存将重试；保存成功前无法切换版本。";
                ForgeWorldAdapter.warning(player, message);
            }
        }

        @Override protected ChunkKey key(LevelChunk chunk) { return new ChunkKey(chunk.getPos().x, chunk.getPos().z); }

        @Override protected ChunkSnapshot captureSection(LevelChunk chunk, Projection projection, int section) throws Exception {
            ChunkSnapshot result = TerrainTransfer.capture(level, chunk, projection.residual, section * 16, 16);
            result.dimension = store.dimension();
            return result;
        }

        @Override protected ChunkSnapshot captureNative(LevelChunk chunk, Projection projection) throws Exception {
            ChunkSnapshot captured=TerrainTransfer.capture(level, chunk, projection.residual);
            captured.dimension=level.dimension().location().toString();
            return captured;
        }

    }

    // Conservative accounting for retained arrays, strings, collection entries and object overhead.
    static long retainedBytes(ChunkSnapshot snapshot) { return snapshot.retainedBytes(); }

    static void worldOpened(ServerLevel level) {
        if (level.dimension() != Level.OVERWORLD) return;
        if (BlockBoxWorldStore.openNative(level)) {
            WorldAccess.nativeStarted();
            var box=BlockBoxWorldStore.session(level);
            if (box!=null) ZoneEntry.open(level.getServer(),box.manifest());
            if (!AutoRuntime.managed()) {
                try {
                    var path = level.getServer().getWorldPath(LevelResource.ROOT).resolve("nexus/main-binding.json");
                    AutoRuntime.bindWorld(WorldBinding.openMain(path, Nexus.VERSION));
                    WorldAccess.zoneBoundaryBlocked(BlockBoxWorldStore.session(level) != null);
                } catch (IOException failed) { throw new LoadFailure(failed); }
            }
            return;
        }
        if (!enabled(level)) return;
        WorldAccess.nativeStarted();
        try {
            StreamingMode.requireProjectionOwner(level.getServer().getWorldPath(LevelResource.ROOT));
            context(level);
            if (BlockBoxWorldStore.session(level) != null) WorldAccess.zoneBoundaryBlocked(true);
        } catch (RuntimeException failed) {
            if (!WorldAccess.discardProjectionRead(failed)) throw failed;
            level.getServer().halt(false);
        }
    }

    private static List<Context> dimensions(Context member) {
        List<Context> result=new ArrayList<>();
        synchronized (WORLDS) {
            for(Context each:WORLDS.values()) if(each.binding.worldId.equals(member.binding.worldId)) result.add(each);
        }
        return result;
    }

    public static boolean canOpenLan(MinecraftServer server) {
        if (server.isDedicatedServer()) return true;
        ServerLevel level = server.overworld();
        if (level == null) return true;
        var context = WORLDS.get(level);
        boolean scoped = context != null && context.store.scopeId() != null;
        boolean ready = context == null || context.restart == null && context.writes != null;
        if (ready && !scoped && !ZoneTicketManager.hasZone(level) && !ZoneTicketManager.hasBox(level) && !AutoRuntime.managed()) return true;
        var client = Minecraft.getInstance();
        if (client.player != null) client.player.displayClientMessage(NexusScreen.text(
            ready || scoped ? "epoch_nexus.gui.lan_active" : "epoch_nexus.gui.lan_loading"), false);
        return false;
    }

    // LAN ends the cross-instance session. The existing terrain writer still
    // owns the selected checkpoint until the actual server stop.
    static void tickPublished(MinecraftServer server) {
        var context = WORLDS.get(server.overworld());
        if (context == null) return;
        try { tickStorage(context); }
        catch (Exception failed) { context.saveFailed(failed); }
    }

    static boolean checkpointPlayer(net.minecraft.server.level.ServerPlayer player) {
        return !(player.getServer() instanceof net.minecraft.client.server.IntegratedServer server)
            || !server.isPublished() || server.isSingleplayerOwner(player.getGameProfile());
    }

    private static void updatePlayer(Context context) {
        for (var player : context.level.getServer().getPlayerList().getPlayers()) {
            if (checkpointPlayer(player)) {
                context.player = player;
                return;
            }
        }
    }

    static boolean enabled(ServerLevel level) {
        return ModernPlatform.client()
            && level.getServer() instanceof net.minecraft.client.server.IntegratedServer integrated
            && (!integrated.isPublished() || WORLDS.containsKey(integrated.overworld()))
            && !BlockBoxWorldStore.nativeSave(level.getServer());
    }

    private static Context context(ServerLevel level) {
        if (!enabled(level)) return null;
        synchronized (WORLDS) {
            Context context = WORLDS.get(level);
            // Chunk reads can precede LevelEvent.Load. An existing native mount has
            // already selected its Anvil writer even before openNative binds the level.
            if (context==null && Files.exists(level.getServer().getWorldPath(LevelResource.ROOT)
                    .resolve(BlockBoxMounts.MARKER))) return null;
            // stopServer drains pending full-chunk futures and fires ChunkEvent.Load while
            // closing. Finish those callbacks against their existing projection. Acquiring
            // a new session here would both violate the handoff and strand vanilla's unload.
            if (context!=null && !WorldAccess.idle()) return context;
            if (WorldAccess.closing() || level.getServer().isStopped()) return null;
            try {
                WorldAccess.requireNative();
                if (context!=null) return context;
                if (level.dimension() == Level.OVERWORLD) context = new Context(level);
                else {
                    ServerLevel primaryLevel=level.getServer().overworld();
                    if (primaryLevel==null) throw new IOException("Primary world is unavailable");
                    Context primary=context(primaryLevel);
                    if (primary==null) return null;
                    context = new Context(level,primary);
                }
                WORLDS.put(level, context);
            }
            catch (IllegalStateException refused) {
                if (WorldAccess.closing()) return null;
                throw new LoadFailure(refused);
            }
            catch (Exception error) { throw new LoadFailure(error); }
            return context;
        }
    }

    private static final String CACHED_LIGHT = "NexusDeferredCachedLight";
    private static final List<String> LIGHT_ARRAYS = List.of("BlockLight", "SkyLight");

    /** Some loaders check marker presence, others queue arrays even when the marker is false. */
    static void isolateCachedLighting(CompoundTag tag, boolean reusable) {
        boolean keep = reusable && tag.contains("isLightOn", Tag.TAG_BYTE);
        ListTag lights = new ListTag();
        for (Tag value : tag.getList("sections", Tag.TAG_COMPOUND)) {
            CompoundTag section = (CompoundTag) value;
            CompoundTag copy = keep ? new CompoundTag() : null;
            if (keep) {
                copy.putByte("Y", section.getByte("Y"));
                lights.add(copy);
            }
            for (String name : LIGHT_ARRAYS) {
                if (keep && section.contains(name)) {
                    if (section.contains(name, Tag.TAG_BYTE_ARRAY) && section.getByteArray(name).length == DataLayer.SIZE)
                        copy.put(name, section.get(name));
                    else keep = false;
                }
                section.remove(name);
            }
        }
        if (keep) {
            CompoundTag saved = new CompoundTag();
            saved.put("isLightOn", tag.get("isLightOn"));
            saved.put("sections", lights);
            tag.put(CACHED_LIGHT, saved);
        } else tag.remove(CACHED_LIGHT);
        tag.remove("isLightOn");
    }

    /** Return vanilla queue data, or give an opaque cache back to native read hooks for validation. */
    static ListTag finishCachedLighting(CompoundTag tag, boolean admitted) {
        CompoundTag saved = tag.getCompound(CACHED_LIGHT);
        tag.remove(CACHED_LIGHT);
        if (!admitted || !saved.contains("isLightOn", Tag.TAG_BYTE)) return null;
        ListTag lights = saved.getList("sections", Tag.TAG_COMPOUND);
        ListTag sections = tag.getList("sections", Tag.TAG_COMPOUND);
        if (sections.size() != lights.size()) return null;
        for (int i = 0; i < sections.size(); i++) {
            if (!sections.getCompound(i).contains("Y", Tag.TAG_BYTE)
                || sections.getCompound(i).getByte("Y") != lights.getCompound(i).getByte("Y")) return null;
        }
        if (saved.getBoolean("isLightOn")) return lights;
        // An explicitly false marker is not vanilla light. Never mark this chunk lit ourselves.
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag data = lights.getCompound(i);
            for (String name : LIGHT_ARRAYS)
                if (data.contains(name)) sections.getCompound(i).put(name, data.get(name));
        }
        tag.putBoolean("isLightOn", false);
        return null;
    }

    private static void restoreCachedLighting(ServerLevel level, LevelChunk chunk, ListTag lights) {
        if (lights == null) return;
        level.getChunkSource().getLightEngine().retainData(chunk.getPos(), true);
        for (Tag value : lights) {
            CompoundTag section = (CompoundTag) value;
            net.minecraft.core.SectionPos pos = net.minecraft.core.SectionPos.of(chunk.getPos(), section.getByte("Y"));
            if (section.contains("BlockLight", 7)) ForgeWorldAdapter.queueLight(level,
                net.minecraft.world.level.LightLayer.BLOCK, pos, new DataLayer(section.getByteArray("BlockLight")), true);
            if (section.contains("SkyLight", 7)) ForgeWorldAdapter.queueLight(level,
                net.minecraft.world.level.LightLayer.SKY, pos, new DataLayer(section.getByteArray("SkyLight")), true);
        }
        chunk.setLightCorrect(true);
    }

    /** Called only for scheduleChunkLoad, never for the native save path's blocking existence read. */
    public static CompletableFuture<Optional<CompoundTag>> loading(CompletableFuture<Optional<CompoundTag>> nativeRead,
            ServerLevel level, ChunkPos pos, Executor chunkQueue) {
        var routed=TerrainGeneration.loading(nativeRead,level,pos,chunkQueue);
        if (routed!=null) return routed;
        if (level.getServer().isSameThread()) return admitRead(nativeRead,level,pos);
        if (!enabled(level) || projectionDraining(level)) return nativeRead;
        // Generation can start on a worker. Use the queue pumped by getChunk's
        // managedBlock, not the server tick queue. Do not wait for the disk read
        // here, and never construct a Context or inspect detached chunks here.
        return enqueueRead(chunkQueue, () -> admitRead(nativeRead,level,pos));
    }

    static <T> CompletableFuture<T> enqueueRead(Executor chunkQueue,
            java.util.function.Supplier<CompletableFuture<T>> admission) {
        try {
            return CompletableFuture.supplyAsync(admission,chunkQueue).thenCompose(read -> read);
        } catch (RejectedExecutionException stopped) {
            return CompletableFuture.failedFuture(new LoadFailure(stopped));
        }
    }

    private static CompletableFuture<Optional<CompoundTag>> admitRead(CompletableFuture<Optional<CompoundTag>> nativeRead,
            ServerLevel level, ChunkPos pos) {
        if (projectionDraining(level) || !enabled(level)) return nativeRead;
        if (!level.getServer().isSameThread()) throw new LoadFailure(new IOException("Native chunk queue did not run on server thread"));
        Context context = context(level); if (context == null) return nativeRead;
        ChunkKey key = new ChunkKey(pos.x, pos.z);
        try {
            if (context.detached.containsKey(key)) context.flushKey(key);
        } catch (Exception error) {
            if (WorldAccess.discardProjectionRead(error)) return nativeRead;
            context.failure = error;
            throw new LoadFailure(error);
        }
        return context.reads.<Optional<CompoundTag>, Optional<CompoundTag>>submit(key, nativeRead, nativeTag -> {
            try {
                if (projectionDraining(level)) return nativeTag;
                if (context.store.discarded(key)) return Optional.empty();
                // Admit that coordinate from authority, or take vanilla's missing-chunk path.
                net.minecraft.nbt.Tag nativeStructures=null;
                if(context.invalidPrivateCache.contains(key)) {
                    nativeStructures=nativeTag.map(root->root.get("structures")).orElse(null);
                    nativeTag=Optional.empty();
                }
                if (nativeTag.isPresent()) {
                    nativeTag.get().remove(CACHED_LIGHT); // Only this read may stage a deferred cache.
                    Projection saved = readProjection(nativeTag.get());
                    if (reusable(context, saved, context.store.revision(key), nativeTag.get())) {
                        isolateCachedLighting(nativeTag.get(), true); return nativeTag;
                    }
                }
                ChunkStore.Versioned canonical = context.store.read(key);
                if (canonical == null) return nativeTag;
                context.incoming.put(key, canonical);
                // An absent native file must not start a second version's terrain generator.
                CompoundTag tag = nativeTag.orElseGet(CompoundTag::new);
                if(nativeStructures!=null)tag.put("structures",nativeStructures.copy());
                tag.putString("Status", ForgeWorldAdapter.FULL_STATUS); tag.putInt("xPos", pos.x); tag.putInt("zPos", pos.z);
                isolateCachedLighting(tag, false);
                return Optional.of(tag);
            } catch (Exception error) { context.failure = error; throw new LoadFailure(error); }
         }).handle((value, failure) -> {
            if (failure != null) {
                if (WorldAccess.discardProjectionRead(failure)) return Optional.empty();
                throw new LoadFailure(failure);
            }
            return value.map(tag -> tag.copy());
        });
    }

    // In 1.18 the synchronous disk read and decode share one task on the
    // ChunkMap main queue. A peer's admission receipt must run on that queue too.
    public static CompoundTag loadingSync(CompoundTag nativeTag, ServerLevel level, ChunkPos pos,
                                          net.minecraft.util.thread.BlockableEventLoop<?> queue) {
        try {
            var read=CompletableFuture.completedFuture(Optional.ofNullable(nativeTag));
            var routed=TerrainGeneration.loading(read,level,pos,queue);
            if (routed==null) return admitRead(read,level,pos).get(30,TimeUnit.SECONDS).orElse(null);
            if (!routed.isDone()) queue.managedBlock(routed::isDone);
            return routed.join().orElse(null);
        }
        catch (Exception error) { throw new LoadFailure(error); }
    }

    public static void objectTags(ServerLevel world,ChunkPos pos,CompoundTag tag) {
        if (projectionDraining(world)) return;
        if (ZoneTicketManager.stripMirrorObjects(world, pos, tag)) return;
        Context context=context(world); if (context==null) return;
        try {
            ChunkKey key=new ChunkKey(pos.x,pos.z);
            if(context.invalidPrivateCache.contains(key)) { tag.remove("block_ticks"); tag.remove("fluid_ticks"); }
            NativeTicks.nativeTags(world,context.objects,key,tag);
        }
        catch (Exception failure) {
            if (!WorldAccess.discardProjectionRead(failure)) throw new LoadFailure(failure);
        }
    }
    private static java.lang.reflect.Field entityManager;
    private static java.lang.reflect.Field entityManagerField() throws IOException {
        if (entityManager==null) {
            java.lang.reflect.Field fallback=null;
            for (java.lang.reflect.Field field:ServerLevel.class.getDeclaredFields()) {
                if(java.lang.reflect.Modifier.isStatic(field.getModifiers())
                        || field.getType()!=net.minecraft.world.level.entity.PersistentEntitySectionManager.class) continue;
                String name=field.getName();
                if("entityManager".equals(name) || "f_143244_".equals(name)) {
                    field.setAccessible(true);entityManager=field;break;
                }
                if(fallback==null) fallback=field;
            }
            if(entityManager==null && fallback!=null) { fallback.setAccessible(true);entityManager=fallback; }
            if(entityManager==null) throw new IOException("Missing native entity manager");
        }
        return entityManager;
    }
    static void settlePrivateTracking(ServerLevel level,net.minecraft.server.level.ServerPlayer player) throws Exception {
        // Only drive entity-page admission/unloads and native player distance maps. The world's
        // simulation, AI, spawning, random ticks and scheduled updates remain stopped.
        ((net.minecraft.world.level.entity.PersistentEntitySectionManager<?>)entityManagerField().get(level)).tick();
        level.getChunkSource().move(player);
        level.getChunkSource().chunkMap.getDistanceManager().getNaturalSpawnChunkCount();
    }
    public static net.minecraft.world.level.entity.ChunkEntities<?> objectLoad(net.minecraft.world.level.entity.ChunkEntities<?> nativePage,Object manager) {
        try {
            java.lang.reflect.Field field=entityManagerField();
            for (Context context:new ArrayList<>(WORLDS.values())) if(field.get(context.level)==manager) {
                ChunkPos pos=nativePage.getPos();
                if (projectionDraining(context.level) || !ZoneTicketManager.canTick(context.level, pos.toLong()))
                    return ModernTerrain.nativePage(nativePage,List.of());
                ChunkKey key=new ChunkKey(pos.x,pos.z);
                List<net.minecraft.world.entity.Entity> roots=context.adapter.projectColumn(context.level, context.objects, key, false,
                        context.deferredAnchors,at->arrowTerrain(context,at));
                if(roots==null && context.invalidPrivateCache.contains(key)) roots=Collections.emptyList();
                if (roots != null) return ModernTerrain.nativePage(nativePage,roots);
            }
            return nativePage;
        } catch (Exception failed) {
            if (WorldAccess.discardProjectionRead(failed))
                return ModernTerrain.nativePage(nativePage,List.of());
            throw new LoadFailure(failed);
        }
    }

    private static ActorArrowAnchor.Terrain arrowTerrain(Context context,ChunkKey key) throws IOException {
        Resident<LevelChunk> resident=context.loaded.get(key);
        if (context.applying || resident==null || resident.projection.revision<=0
                || context.changed.contains(key) || context.writes!=null && context.writes.isPending(key)
                || resident.projection.revision!=context.store.revision(key)) return null;
        return context.objects.arrowTerrain(key,resident.projection.revision,
                (record,anchor)->NativeArrowAnchors.cell(resident.chunk,anchor));
    }

    private static void retryDeferredAnchors(Context context,int pageBudget) throws Exception {
        context.deferredAnchors.retry(context.level,context.objects,key->arrowTerrain(context,key),
                (actor,admitted)->ForgeWorldAdapter.project(context.level,actor,admitted),pageBudget);
    }

    public static void objectSave(ServerLevel level,net.minecraft.world.level.entity.ChunkEntities<?> nativePage) {
        if (projectionDraining(level) || !ZoneTicketManager.canTick(level, nativePage.getPos().toLong())) return;
        Context context=WORLDS.get(level); if(context==null || context.writes==null) return;
        ChunkPos pos=nativePage.getPos(); ChunkKey key=new ChunkKey(pos.x,pos.z);
        try {
            List<?> entities=nativePage.getEntities().collect(java.util.stream.Collectors.toList());
            context.adapter.saveActors(context.objects, key, entities, context.lease);
        } catch (Exception failed) {
            context.saveFailed(failed);
            if (!WorldAccess.discardProjectionRead(failed)) throw new LoadFailure(failed);
        }
    }
    public static ProtoChunk decoded(ProtoChunk nativeChunk, ServerLevel level, ChunkPos pos, CompoundTag tag) {
        if (projectionDraining(level)) return nativeChunk;
        Context context = context(level); if (context == null) return nativeChunk;
        try {
            LevelChunk chunk = nativeChunk instanceof ImposterProtoChunk wrapper ? wrapper.getWrapped() : null;
            ChunkKey key = new ChunkKey(pos.x, pos.z);
            boolean quarantined=context.invalidPrivateCache.contains(key);
            ChunkStore.Versioned canonical = context.incoming.remove(key);
            if (context.detached.containsKey(key)) {
                context.flushKey(key); canonical = context.store.read(key);
            }
            Projection projection = quarantined ? null : readProjection(tag);
            if (projection != null && (!context.binding.worldId.equals(projection.worldId) || projection.revision < 0))
                throw new IOException("Native chunk belongs to a different world");
            boolean admitted = chunk != null && reusable(context, projection, context.store.revision(key), tag);
            ListTag cachedLight = finishCachedLighting(tag, admitted);
            if (admitted) {
                restoreCachedLighting(level, chunk, cachedLight);
                context.projections.put(chunk, projection); context.nativeCacheHits++;
                if (ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN) context.witness.admit(key,chunk,projection);
                return new ImposterProtoChunk(chunk, false);
            }
            long latestRevision = context.store.revision(key);
            if(quarantined && latestRevision==0) {
                // scheduleChunkLoad can have delivered the old disk tag just before promotion.
                return ForgeWorldAdapter.emptyChunk(level, pos);
            }
            ChunkStore.Versioned refreshed = canonical != null && canonical.revision == latestRevision ? canonical : context.store.read(key);
            if (canonical != null && refreshed == null) throw new IOException("Committed chunk disappeared during loading");
            if (!quarantined && projection == null && tag.contains(PROJECTION) && refreshed == null)
                throw new IOException("Empty native projection without an authoritative column");
            canonical = refreshed;
            if (canonical != null) {
                if (chunk == null) chunk = new LevelChunk(level, nativeChunk, null);
                TerrainTransfer.Prepared prepared = TerrainTransfer.prepare(level, canonical.chunk);
                context.applying = true;
                try { TerrainTransfer.apply(level, chunk, prepared); } finally { context.applying = false; }
                projection = new Projection(); projection.worldId = context.binding.worldId;
                projection.revision = canonical.revision; projection.residual = prepared.residual();
                projection.format = prepared.cacheStamp; projection.cacheStamp = projection.format; context.terrainConversions++;
            }
            if (chunk != null) {
                if (projection == null) projection = initialProjection(context.binding.worldId);
                context.projections.put(chunk, projection);
                if (ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN && canonical != null) context.witness.admit(key,chunk,projection);
                return new ImposterProtoChunk(chunk, false);
            }
            return nativeChunk;
        } catch (Exception error) {
            if (WorldAccess.discardProjectionRead(error)) return nativeChunk;
            context.failure = error;
            throw new LoadFailure(error);
        }
    }

    public static CompoundTag encoded(CompoundTag tag, ServerLevel level, ChunkAccess access) {
        if (ZoneTicketManager.stripMirrorObjects(level, access.getPos(), tag)) {
            tag.remove(PROJECTION);
            return tag;
        }
        ModernOptics.sanitizeSavedLight(tag, level, access);
        Context context = WORLDS.get(level);
        if (context == null || !(access instanceof LevelChunk chunk)) return tag;
        Projection projection = context.projections.get(chunk);
        try {
            ChunkKey key = new ChunkKey(chunk.getPos().x, chunk.getPos().z);
            if (projection == null) {
                projection = initialProjection(context.binding.worldId);
                context.projections.put(chunk, projection);
                if (context.loaded.size() >= MAX_LOADED && !context.loaded.containsKey(key)) throw new IOException("Native resident chunk budget exhausted");
                context.loaded.put(key, new Resident<>(chunk, projection));
                if (!ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN && !WorldAccess.closing()) repairPrivatePoi(context, chunk, key);
                if (context.writes != null) context.changed.add(key);
            }
            // Native files are caches. Record only acknowledged revision; pending edits stay queued.
            // Reload always resolves authority, and unload retains pending data independently.
            if (context.writes!=null) NativeTicks.capture(context.level,chunk,context.objects,context.lease);
            context.nativeSaved(chunk, projection, () -> NativeSections.evidence(tag, context.level.getMinSection(), context.level.getMaxSection()));
            writeProjection(tag, savedProjection(context, projection, new ChunkKey(chunk.getPos().x, chunk.getPos().z)));
            return tag;
        } catch (Exception error) { tag.remove(PROJECTION); context.saveFailed(error); return tag; }
    }

    /** Called for the quart cell that a native biome operation actually changed or repainted. */
    public static void biomeEdited(ChunkAccess access, int quartX, int quartY, int quartZ) {
        if (!(access instanceof LevelChunk chunk) || !(chunk.getLevel() instanceof ServerLevel level)) return;
        Context context = WORLDS.get(level);
        if (context == null || context.applying || context.writes == null) return;
        if (ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN) context.witness.forget(new ChunkKey(chunk.getPos().x,chunk.getPos().z));
        Projection projection = context.projections.get(chunk);
        if (projection != null && projection.residual != null) {
            projection.residual.editQuart(quartX, quartY, quartZ);
            dirty(access, true);
        }
    }

    public static net.minecraft.world.level.block.state.BlockState blockChanged(net.minecraft.world.level.block.state.BlockState previous,
            LevelChunk chunk, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState next) {
        if (previous != null && previous != next && chunk.getLevel() instanceof ServerLevel) {
            ZoneWorld.changed(chunk.getLevel(),pos.getX(),pos.getY(),pos.getZ());
            Context context = WORLDS.get((ServerLevel)chunk.getLevel());
            if (context != null && context.writes != null && !context.applying) {
                if (ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN) context.witness.forget(new ChunkKey(chunk.getPos().x,chunk.getPos().z));
                context.objects.edited(new ChunkKey(chunk.getPos().x,chunk.getPos().z),pos.getX(),pos.getY(),pos.getZ());
                dirty(chunk,true);

            } else if (context == null) {
                var box = BlockBoxWorldStore.session((ServerLevel) chunk.getLevel());
                if (box != null) box.changed(pos);
            }
        }
        return previous;
    }

    static void restoreDragonFight(net.minecraft.server.MinecraftServer server) {
        if (!DragonFightTransfer.waiting(server)) return;
        Context primary = WORLDS.get(server.overworld());
        if (primary == null || primary.restart != null || primary.failure != null) return;
        ServerLevel end = server.getLevel(Level.END);
        Context context = end == null ? null : WORLDS.get(end);
        DragonFightTransfer.restore(server, context == null ? null : context.store,
                context == null ? null : context.lease,
                state -> end != null && NativeDragonFight.activate(NativeDragonFight.prepare(end, state)),
                state -> NativeDragonFight.restoreDurable(end, state));
    }

    public static void dirty(ChunkAccess access, boolean dirty) {
        if (!dirty || !(access instanceof LevelChunk chunk) || !(chunk.getLevel() instanceof ServerLevel level)) return;
        Context context = WORLDS.get(level);
        if (context != null && !context.applying) {
            Projection projection = context.projections.get(chunk); if (projection != null) projection.cacheStamp = null;
            if (context.writes != null && ZoneTicketManager.canTick(level, chunk.getPos().toLong()))
                context.changed.add(new ChunkKey(chunk.getPos().x, chunk.getPos().z));
        }
    }

    /** Vanilla otherwise turns arbitrary chunk-read failures into new empty/generatable chunks. */
    private static boolean projectionDraining(ServerLevel level) {
        return WorldAccess.zoneProjection() != null && (WorldAccess.draining() || level.getServer().isStopped());
    }

    /** A chunk admitted solely to drain a projection must never replace a valid native cache. */
    public static boolean canSaveProjectionChunk(ChunkAccess chunk) {
        if (!WorldAccess.draining()) return true;
        // A native peer owns its Anvil data. Only the streaming mount has a disposable
        // cache. Clearing a native dirty flag here loses edits since the last chunk save.
        var mount = WorldAccess.zoneProjection();
        if (mount == null || mount.bounds.isBlockBox()) return true;
        chunk.setUnsaved(false);
        return false;
    }

    public static void rejectFallback(Throwable failure) {
        if (WorldAccess.discardProjectionRead(failure)) return;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof LoadFailure)
            throw new net.minecraft.ReportedException(net.minecraft.CrashReport.forThrowable(
                    new IllegalStateException("Authority chunk could not be restored; refusing regeneration", cause), "Epoch Nexus terrain load"));
    }

    static void loaded(ServerLevel level, LevelChunk chunk) {
        if (projectionDraining(level)) return;
        ZoneWorld.loaded(level,chunk,chunk.getPos().x,chunk.getPos().z,level.getMinSection(),level.getMaxSection());
        Context context = context(level);
        if (context == null) {
            BlockBoxWorldStore.chunkLoaded(level, chunk);
            return;
        }
        try {
            if (context.loaded.size() >= MAX_LOADED) throw new IOException("Native resident chunk budget exhausted");
            ChunkKey key = new ChunkKey(chunk.getPos().x, chunk.getPos().z);
            Projection projection = context.projections.get(chunk);
            if (projection == null) {
                projection = initialProjection(context.binding.worldId);
                context.projections.put(chunk, projection);
            }
            // A prepared native chunk can become FULL after the handoff's resident scan.
            // Reconcile at registration too: its early decode may predate the source's final commit.
            if (context.writes != null && context.writes.isPending(key)) context.flushKey(key);
            long revision = context.store.revision(key);
            ChunkStore.Versioned latest = revision == projection.revision ? null : context.store.read(key);
            if (latest != null && latest.revision != projection.revision) {
                TerrainTransfer.Prepared prepared = TerrainTransfer.prepare(level, latest.chunk);
                context.applying = true;
                try { TerrainTransfer.apply(level, chunk, prepared); } finally { context.applying = false; }
                projection.revision = latest.revision; projection.residual = prepared.residual();
                projection.format = prepared.cacheStamp; projection.cacheStamp = projection.format; context.terrainConversions++;
                if (ForgeWorldAdapter.TRACK_IMPORTED_TERRAIN) context.witness.admit(key,chunk,projection);
                level.getChunkSource().getLightEngine().lightChunk(chunk, false);
            }
            context.loaded.put(key, new Resident<>(chunk, projection));
            context.deferredAnchors.terrainLoaded(key);
            // Forge fires Load after registering both native tick containers. A decoded column
            // that became FULL after the resident scan must replace its private scheduled ticks.

            if (!WorldAccess.closing()) repairPrivatePoi(context,chunk,key);
            if (context.writes != null && projection.revision == 0 && ZoneTicketManager.canTick(level, chunk.getPos().toLong()))
                context.changed.add(key);
        } catch (Exception error) {
            if (WorldAccess.discardProjectionRead(error)) return;
            context.failure = error;
            throw new LoadFailure(error);
        }
    }

    static void unloaded(ServerLevel level, LevelChunk chunk) {
        ZoneWorld.unload(level,chunk,chunk.getPos().x,chunk.getPos().z);
        Context context = WORLDS.get(level); if (context == null) return;
        try {
            ChunkKey key = new ChunkKey(chunk.getPos().x, chunk.getPos().z);
            context.deferredAnchors.terrainUnloaded(key);
            context.witness.forget(key);

            // Native mutation hooks already mark actual edits. Unload itself is not a terrain edit.
            // Keep the chunk reachable until any final dirty generation is durably acknowledged.
            context.detach(key);
            context.objects.unload(key);
        } catch (Exception error) { context.saveFailed(error); }
    }

    record ColumnAccess(WorldService service, ChunkStore.Lease lease) {}

    static ColumnAccess columnAccess(ServerLevel level) throws IOException {
        var context = context(level);
        if (context == null || context.lease == null || context.lease.scopeId == null)
            throw new IOException("时区交互缺少区块写权凭据");
        var service = context.openWorldService();
        return new ColumnAccess(service, context.lease);
    }

    static void saveDrops(ServerLevel level, List<com.nobodiiiii.nexus.runtime.DropLedger.Drop> drops, boolean arriving) throws Exception {
        // The native entity manager already owns the change. The mount holds its handoff until acknowledged.
        if (BlockBoxWorldStore.session(level) != null) return;
        var context = context(level);
        if (context == null || context.writes == null) throw new IOException("掉落物持久化写权已失效");
        var columns = new HashSet<ChunkKey>();
        for (var drop : drops) {
            var point = arriving ? drop.at() : drop.from();
            var key = new ChunkKey((int)Math.floor(point.x()) >> 4, (int)Math.floor(point.z()) >> 4);
            if (ZoneTicketManager.canTick(level, ChunkPos.asLong(key.x, key.z))) columns.add(key);
        }
        context.adapter.capture(level, context.objects, context.lease, columns);
        context.objects.flush(context.lease);
        context.flush();
    }

    static void flushInteraction(ServerLevel level, BlockPos position) throws Exception {
        if (BlockBoxWorldStore.session(level) != null) {
            var chunk=level.getChunkSource().getChunkNow(position.getX()>>4,position.getZ()>>4);
            if (chunk!=null) chunk.setUnsaved(true);
            return;
        }
        var context = context(level);
        if (context == null || context.writes == null || !ZoneTicketManager.ownsPosition(level, position))
            throw new IOException("时区交互目标的持久化写权已失效");
        var key = new ChunkKey(position.getX() >> 4, position.getZ() >> 4);
        context.runtimeTerrainChanged(key);
        context.adapter.capture(level, context.objects, context.lease, java.util.List.of(key));
        context.objects.flush(context.lease);
        context.flush();
    }

    static void tick(ServerLevel level) throws Exception {
        Context context = context(level);
        if (BlockBoxWorldStore.session(level) != null) {
            ZoneBoxRuntime.tick(level, level.players().isEmpty() ? null : level.players().get(0));
            if (context == null || BlockBoxWorldStore.nativeSave(level.getServer())) return;
        } else if (context == null) return;
        else {
            ZoneCrossInteraction.tick(level);
            ZoneObserverSession.publishPlayerPose(level);
            ZoneObserverSession.followSharedView(level);
        }
        if (context.zoneTickets != null && context.lease != null && context.lease.scopeId != null) {
            var session = ZoneLocalSession.state();
            context.zoneTickets.tickMirrors(context.store, key -> zoneEntityRevision(context, key),
                (key, basis, revision, terrain) -> installZoneMirror(context, key, basis, revision, terrain),
                column -> {
                    if (!ZoneTicketManager.canTick(level, column.getPos().toLong()))
                        for (var player : level.getChunkSource().chunkMap.getPlayers(column.getPos(), false))
                            sendZoneColumn(level, column, player);
                }, session == null ? null : session.focusChunk());
            var drops = context.zoneTickets.drops;
            if (drops != null) {
                var current = session == null ? null : session.current();
                // Column ownership is versioned by the writer lease, independently of the camera layout.
                drops.tick(context.zoneTickets.bounds(), 0,
                    current != null && ZoneLocalSession.interactions() && context.writes != null);
            }
            context.zoneTickets.confineEntities();
        }
        tickStorage(context);
    }

    private static void tickStorage(Context context) throws Exception {
        updatePlayer(context);
        for (Context other:dimensions(context)) if (other!=context) {
            if (other.failure!=null) throw new IOException("Dimension requires recovery",other.failure);
            try { retryDeferredAnchors(other,8); other.publishTick(other.binding.worldId); }
            catch (Exception error) { other.saveFailed(error); }
        }
        if (context.failure != null) throw new IOException("Streaming world stopped", context.failure);
        try {
            retryDeferredAnchors(context,8);
            context.publishTick(context.binding.worldId);
            context.saves.check();
        } catch (Exception error) { context.saveFailed(error); }
        Nexus.bridge().diagnostics.put("streamingProtocol", StreamingMode.PROTOCOL);
        Nexus.bridge().diagnostics.put("streamingWorldId", context.binding.worldId);
        if (!Features.DETAILS) return;
        Nexus.bridge().diagnostics.put("streamingLoaded", context.loaded.size());
        Nexus.bridge().diagnostics.put("nativeTerrainCacheHits", context.nativeCacheHits);
        Nexus.bridge().diagnostics.put("terrainConversions", context.terrainConversions);
        if (context.ticks % 20 == 0) {
            Nexus.bridge().diagnostics.put("authorityCache", context.store.diagnostics());
            Nexus.bridge().diagnostics.put("terrainTimings", TerrainMetrics.diagnostics());
        }
        Nexus.bridge().diagnostics.put("streamingDirty", context.writes == null ? 0 : context.writes.pendingCount());
        Nexus.bridge().diagnostics.put("streamingDetached", context.detached.size());
        Nexus.bridge().diagnostics.put("streamingDetachedBytes", context.detachedBytes);
        Nexus.bridge().diagnostics.put("streamingTicks", ++context.ticks);
    }

    private static long zoneEntityRevision(Context context, ChunkKey key) {
        var resident = context.loaded.get(key);
        if (resident == null || context.changed.contains(key) || context.writes != null && context.writes.isPending(key))
            return -1;
        return resident.projection.revision;
    }

    private static CompletableFuture<LevelChunk> installZoneMirror(Context context, ChunkKey key, long basis, long revision,
                                                                  ChunkStore.Versioned latest) throws Exception {
        var resident = context.loaded.get(key);
        if (resident == null || resident.projection.revision != basis
            || ZoneTicketManager.canTick(context.level, resident.chunk.getPos().toLong())) return null;
        if (latest == null) {
            context.witness.advance(key, resident.projection, revision);
            resident.projection.revision = revision;
            return null;
        }
        if (!applyPublished(context, resident, latest, true)) return CompletableFuture.completedFuture(resident.chunk);
        var light = context.level.getChunkSource().getLightEngine();
        ZoneLightBoundary.seed(latest.chunk, context.level.dimensionType().hasSkyLight(), (layer, section, data) -> ForgeWorldAdapter.queueLight(context.level, layer, section, data, false));
        return light.lightChunk(resident.chunk, false).thenApply(chunk -> resident.chunk);
    }

    static void configureSnapshot(ServerLevel level, Snapshot snapshot, double x, double z) {
        if (!enabled(level)) throw new IllegalStateException("Epoch Nexus state service is unavailable");
        ChunkKey center = ChunkKey.at(x, z);
        snapshot.x0 = center.x * 16;
        snapshot.z0 = center.z * 16;
    }

    static void writeCarry(ServerLevel level, Path file, WorldExtras.Carry carry) throws IOException {
        Context context = context(level);
        if (context == null) throw new IOException("Missing world authority");
        context.saves.writeCarry(file, carry);
    }

    static Snapshot readSnapshot(ServerLevel level, Path snapshot) throws IOException {
        Context context = context(level);
        if (context == null) throw new IOException("Missing world authority");
        return context.saves.read(snapshot, context.store);
    }

    static Path restart(ServerLevel level) {
        Context context = context(level); return context == null ? null : context.restart;
    }

    static void restarted(ServerLevel level) {
        Context context = context(level); if (context != null) context.restart = null;
    }

    static void playerSaved(net.minecraft.server.level.ServerPlayer player) {
        if (!checkpointPlayer(player) || !ZoneObserverSession.permitsSimulation(player)) return;
        var level = ForgeWorldAdapter.level(player);
        var box = BlockBoxWorldStore.session(level);
        // PlayerList.remove saves the departing owner before removing it from
        // level.players(). A subsequent world save can no longer find it there.
        if (box != null && !box.archived() && level.getServer().isSameThread()) {
            try { ZoneObserverSession.checkpointBox(box, player); }
            catch (Exception failed) { Nexus.bridge().diagnostics.put("zoneBoxSaveError", failed.toString()); }
        }
        Context context = WORLDS.get(level.getServer().overworld());
        if (context == null) return;
        context.player = player;
        try { saveRestart(context, true); }
        catch (Exception error) { context.saveFailed(error); }
    }

    static void worldSaved(ServerLevel level) {
        var box = BlockBoxWorldStore.session(level);
        if (box != null && level.getServer().isSameThread()) {
            // A pause or manual save can fall between the periodic player checkpoints.
            // The native owner alone publishes the player. Observers and in-flight loans skip it.
            try {
                if (!box.archived() && !level.players().isEmpty())
                    ZoneObserverSession.checkpointBox(box,level.players().get(0));
                box.worldSaved();
            }
            catch (Exception failed) { Nexus.bridge().diagnostics.put("zoneBoxSaveError", failed.toString()); }
        }
        Context context = WORLDS.get(level);
        if (context == null) return;
        try {
            net.minecraft.server.MinecraftServer server = context.level.getServer();
            if (Level.END.equals(context.level.dimension()) && WorldAccess.mayPublish() && !DragonFightTransfer.waiting(server))
                DragonFightTransfer.remember(server, NativeDragonFight.capture(context.level));
            saveRestart(context, true);
        }
        catch (Exception error) { context.saveFailed(error); }
    }

    private static void saveRestart(Context context, boolean nativeSave) throws Exception {
        if (!WorldAccess.mayPublish() || !context.primary() || context.writes == null || context.failure != null || context.restart != null)
            return;
        if (context.lease.scopeId == null) {
            updatePlayer(context);
            if (context.player == null || !checkpointPlayer(context.player) || !ZoneObserverSession.permitsSimulation(context.player)) return;
        }
        ChunkStore.Lease owner = context.store.lease();
        if (context.lease.epoch != owner.epoch || context.lease.scopeEpoch != owner.scopeEpoch
            || !context.instance.equals(owner.owner)) return;
        if (owner.scopeId != null) {
            for (Context each:dimensions(context)) {
                if (each.writes == null) continue;
                each.adapter.capture(each.level, each.objects, each.lease, each.loaded.keySet());
                for (Resident<LevelChunk> resident:each.loaded.values())
                    if (ZoneTicketManager.canTick(each.level, resident.chunk.getPos().toLong()))
                        NativeTicks.capture(each.level,resident.chunk,each.objects,each.lease);
                each.objects.flush(each.lease);
                each.flush();
            }
            var service = context.openWorldService();
            ZoneObserverSession.checkpoint(context.level.getServer(), service, owner);
            var basis = ZoneObserverSession.checkpointBasis(owner);
            basis.addProperty("nativeSave", nativeSave);
            service.callZone("zoneCheckpointScope", basis, UUID.randomUUID());
            return;
        }
        net.minecraft.server.MinecraftServer server=context.level.getServer();
        Snapshot snapshot = Nexus.instance.captureRecovery(server, context.player);
        for (Context each:dimensions(context)) {
            each.adapter.capture(each.level, each.objects, each.lease, each.loaded.keySet());
            for (Resident<LevelChunk> resident:each.loaded.values()) NativeTicks.capture(each.level,resident.chunk,each.objects,each.lease);
            each.objects.flush(each.lease);
            each.flush();
        }
        context.saves.submit(snapshot, context.binding, context.lease, context.store.checkpoint(context.lease), nativeSave);
    }

    static void verifyImport(ServerLevel level, Path snapshot) throws Exception {
        Context context = context(level);
        if (context == null) throw new IOException("Missing world authority");
        if (context.writes != null) throw new IOException("Cannot overwrite a running authority writer");
        context.imported = context.saves.verify(snapshot, context.binding, context.store, snapshot.equals(context.restart));
    }

    static long projectedRevision(ServerLevel level,LevelChunk chunk) {
        Context context=context(level);
        Projection projection=context.projections.get(chunk);
        return projection==null ? 0 : projection.revision;
    }

    /** Run on the frozen native server thread: one admitted AOI column, no vanilla simulation tick. */

    private static boolean applyPublished(Context context,Resident<LevelChunk> resident,ChunkStore.Versioned latest,boolean force) throws Exception {
        TerrainTransfer.Prepared prepared=TerrainTransfer.prepare(context.level,latest.chunk);
        boolean needsLight = force || !resident.chunk.isLightCorrect();
        context.applying = true;
        try {
            int changed = ForgeWorldAdapter.apply(context.level, resident.chunk, prepared, force);
            if (changed != 0) context.terrainConversions++;
            if (changed == 2) needsLight = true;
        } finally { context.applying = false; }
        resident.projection.revision=latest.revision; resident.projection.residual=prepared.residual();
        resident.projection.format=prepared.cacheStamp; resident.projection.cacheStamp=resident.projection.format;
        context.witness.admit(new ChunkKey(resident.chunk.getPos().x,resident.chunk.getPos().z),resident.chunk,resident.projection);
        return needsLight;
    }

    static void prepareRecovery(ServerLevel level, Snapshot snapshot) throws Exception {
        Context context = context(level);
        if (context == null || context(level.getServer().overworld()).imported == null)
            throw new IOException("Missing verified local checkpoint");
        level.getChunk(snapshot.minChunkX(), snapshot.minChunkZ());
        for (Context each : dimensions(context)) reconcile(each);
        for (Context each : dimensions(context)) {
            ForgeWorldAdapter.reconcile(each.level, each.objects, each.loaded.keySet(), each.deferredAnchors,
                key -> arrowTerrain(each, key));
            retryDeferredAnchors(each, MAX_LOADED);
            for (Resident<LevelChunk> resident : each.loaded.values()) NativeTicks.apply(each.level, resident.chunk, each.objects);
        }
    }

    private static void reconcile(Context context) throws Exception {
        var revisions = context.store.revisions(context.loaded.keySet());
        var lighting = new ArrayList<CompletableFuture<?>>();
        for (var entry : new ArrayList<>(context.loaded.entrySet())) {
            var key = entry.getKey();
            var resident = entry.getValue();
            long latestRevision = revisions.get(key);
            if (latestRevision == 0 || latestRevision == resident.projection.revision) continue;
            var latest = context.store.read(key);
            if (latest == null) throw new IOException("Checkpoint terrain disappeared at " + key);
            boolean relight = applyPublished(context, resident, latest, false);
            if (context.invalidPrivateCache.contains(key)) context.pendingPoiRepair.add(key);
            repairPrivatePoi(context, resident.chunk, key);
            if (relight) lighting.add(context.level.getChunkSource().getLightEngine().lightChunk(resident.chunk, false));
        }
        var source = context.level.getChunkSource();
        var lights = CompletableFuture.allOf(lighting.toArray(CompletableFuture<?>[]::new));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!lights.isDone()) {
            source.getLightEngine().tryScheduleUpdate();
            source.pollTask();
            if (System.nanoTime() >= deadline) throw new IOException("Local checkpoint lighting timed out");
            Thread.sleep(1);
        }
        lights.join();
    }

    /** POIs live in a separate native region. Only repair coordinates whose private cache was rejected. */
    private static void repairPrivatePoi(Context context,LevelChunk chunk,ChunkKey key) {
        if(!context.pendingPoiRepair.remove(key)) return;
        PoiManager manager=context.level.getPoiManager();
        Set<BlockPos> present=new HashSet<>();
        manager.getInChunk(type->true,chunk.getPos(),PoiManager.Occupancy.ANY).forEach(record->present.add(record.getPos()));
        BlockPos.MutableBlockPos cursor=new BlockPos.MutableBlockPos();
        for(int i=0;i<chunk.getSectionsCount();i++) {
            LevelChunkSection section=chunk.getSection(i);
            if(!section.maybeHas(ForgeWorldAdapter::hasPoi)) continue;
            int bottom=chunk.getSectionYFromSectionIndex(i)*16;
            for(int y=0;y<16;y++) for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                var type=ForgeWorldAdapter.poi(section.getBlockState(x,y,z));
                if(type.isEmpty()) continue;
                cursor.set(key.x*16+x,bottom+y,key.z*16+z);
                boolean existed=present.remove(cursor);
                if(existed && manager.getType(cursor).equals(type)) continue;
                BlockPos pos=cursor.immutable();
                if(existed) manager.remove(pos);
                manager.add(pos,type.get());
            }
        }
        for(BlockPos extra:present) manager.remove(extra);
    }

    static void resume(ServerLevel level) throws Exception {
        Context context = context(level); if (context == null) return;
        if (context.failure != null) throw new IOException("Streaming context requires recovery", context.failure);
        if (context.writes != null) {
            WorldSession.requireWriter(context.store, context.lease, context.instance); return;
        }
        long expected = WorldSession.prepareResume(context.store, context.lease, context.imported, context.instance);
        ChunkStore.Lease next=WorldSession.commitResume(context.store,expected,context.instance);
        for (Context each:dimensions(context)) {
            each.becomeWriter(next);
            for (ChunkKey key:each.loaded.keySet())
                if (each.loaded.get(key).projection.revision==0) each.changed.add(key);
        }
        context.imported=null;
    }

    static void flush(ServerLevel level) throws Exception {
        Context context = WORLDS.get(level);
        if (context == null) return;
        for (Context each : dimensions(context)) {

            each.flush();
        }
    }

    /** Seal the requested column and switch readers before the coordinator migrates the database. */
    static long prepareZoneSource(ServerLevel level, ChunkKey key) throws Exception {
        Context context = context(level);
        if (context == null || context.writes == null || WorldAccess.zoneProjection() != null)
            throw new IOException("只有主区权威实例可以封存时区列");
        var ticket = new ChunkPos(key.x, key.z);
        ZoneTicketManager.prepareSource(level, ticket, true);
        try {
            level.getChunk(key.x, key.z);
            var player = level.players().get(0);
            awaitZoneEntities(level, player, key);
            Resident<LevelChunk> resident = context.loaded.get(key);
            if (resident == null) throw new IOException("目标区块尚未原生加载");
            List<ChunkKey> terrain = new ArrayList<>();
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                ChunkKey neighbor = new ChunkKey(key.x + dx, key.z + dz);
                if (!context.loaded.containsKey(neighbor)) level.getChunk(neighbor.x, neighbor.z);
                if (context.zoneTickets == null || !context.zoneTickets.bounds().ownsColumn(neighbor.x, neighbor.z)) terrain.add(neighbor);
            }
            ZoneColumnTransition.preflight(level, key);
            Path authority = Paths.get(context.binding.authority);
            WorldService.open(authority, context.binding.worldId).enableZoneReads();
            List<Context> members = dimensions(context);
            Map<Context, ChunkStore> scoped = new LinkedHashMap<>();
            for (Context each : members) scoped.put(each, each.saves.openStore(authority, each.binding.worldId,
                each.store.dimension(), each.level.getMinSection(), each.level.getMaxSection(), "main", each.instance));
            context.adapter.capture(level, context.objects, context.lease, Collections.singleton(key));
            NativeTicks.capture(level, resident.chunk, context.objects, context.lease);
            for (ChunkKey column : terrain) context.runtimeTerrainChanged(column);
            for (Context each : members) {

                each.pausePublication(each.objects);
            }
            Map<ChunkKey, Long> revisions = context.store.revisions(terrain);
            for (Map.Entry<ChunkKey, Long> publication : revisions.entrySet())
                if (publication.getValue() < 1) throw new IOException("没有可供时区预热的区块封存修订 " + publication.getKey());
            for (Context each : members) each.replaceStore(scoped.get(each), each.objects);
            long revision = revisions.get(key);
            context.zoneSeal = new ZoneColumnTransition.Basis(key, revision);
            return revision;
        } finally { ZoneTicketManager.prepareSource(level, ticket, false); }
    }

    static void resumeZoneSource(ServerLevel level, long scopeEpoch, boolean zoned) throws Exception {
        Context context = context(level);
        if (context == null || WorldAccess.zoneProjection() != null) throw new IOException("当前实例未承载主区");
        Map<Context, ChunkStore> stores = new LinkedHashMap<>();
        Map<Context, ChunkStore.Lease> grants = new LinkedHashMap<>();
        Path authority = Paths.get(context.binding.authority);
        for (Context each : dimensions(context)) {
            ChunkStore next = zoned ? each.store : each.saves.openStore(authority, each.binding.worldId,
                each.store.dimension(), each.level.getMinSection(), each.level.getMaxSection());
            ChunkStore.Lease lease = next.lease();
            if (!each.instance.equals(lease.owner) || zoned != (lease.scopeId != null)
                    || zoned && (!"main".equals(lease.scopeId) || lease.scopeEpoch != scopeEpoch))
                throw new IOException("主区写权代次与宿主授权不一致");
            if (each.writes != null) {
                WorldSession.requireWriter(next, each.lease, each.instance);
                continue;
            }
            stores.put(each, next);
            grants.put(each, lease);
        }
        if (zoned && context.zoneTickets != null && context.zoneMirrorScope != null) {
            var service = WorldService.open(authority, context.binding.worldId);
            var zone = ZoneColumnTransition.registration(service, context.zoneMirrorScope, null, -1, null);
            context.zoneTickets.drops.columnLease(zone.get("scopeEpoch").getAsLong());
            var old = context.zoneTickets.bounds();
            var next = com.nobodiiiii.nexus.zone.ZoneBounds.registered(zone, old.minY, old.maxY);
            for (ChunkKey member : next.columns()) {
                if (old.columns().contains(member)) continue;
                NativeTicks.clear(level, member);
                ZoneColumnTransition.discardActors(level, member);
                context.objects.unload(member);
            }
            context.zoneTickets.updateBounds(next);
        }
        for (Context each : stores.keySet()) {
            each.replaceStore(stores.get(each), each.objects);
            each.becomeWriter(grants.get(each));
        }
        if (zoned && context.zoneTickets == null) {
            var channel = new com.nobodiiiii.nexus.zone.ZoneViewChannel(WorldService.open(authority, context.binding.worldId),
                System.getProperty("nexus.sessionId"), context.instance);
            ZoneTicketManager.startMainPreview(level, channel);
        } else if (!zoned) ZoneTicketManager.stopMainPreview(level.getServer());
    }

    static void saveZoneFallback(ServerLevel level, net.minecraft.server.level.ServerPlayer player) throws Exception {
        Context context = context(level);
        if (context == null) throw new IOException("主区原生投影已关闭");
        context.player = player;

        saveRestart(context, false);
        context.saves.await();
    }

    static void pauseZoneSource(ServerLevel level) throws Exception {
        Context context = context(level);
        if (context == null || WorldAccess.zoneProjection() != null) throw new IOException("当前实例未承载主区");
        for (Context each : dimensions(context)) {

            each.pausePublication(each.objects);
        }
    }

    static void joinZonePlayer(ServerLevel level, net.minecraft.server.level.ServerPlayer player) {
        if (!checkpointPlayer(player)) return;
        var context = context(level.getServer().overworld());
        try {
            if (WorldAccess.zoneProjection() != null)
                ZoneObserverSession.joined(level, player);
            else if (context != null && context.reopenedZone != null)
                ZoneObserverSession.restoreMain(level, player, context.openWorldService());
            else if (level.getServer().isSingleplayerOwner(player.getGameProfile())) {
                var box = BlockBoxWorldStore.session(level.getServer().overworld());
                if (box != null && !box.special() && !box.archived()) {
                    if (level != box.level()) {
                        box.outsideLogin(player.getUUID());
                        ZoneEntry.close(level.getServer());
                    }
                    else ZoneObserverSession.joinObserver(box,player);
                }
            }
        } catch (Exception failure) {
            Nexus.bridge().diagnostics.put("zonePlayerReopenError", failure.toString());
            if (context != null) context.saveFailed(failure);
        }
    }

    static void bindReopenedZoneClimate(ServerLevel level) {
        var context = context(level);
        if (context == null || context.reopenedZone == null || context.zoneTickets == null || context.reopenedZoneClimateBound) return;
        String session = System.getProperty("nexus.sessionId", "");
        if (session.isEmpty()) return;
        var service = context.openWorldService();
        context.zoneTickets.bindClimate(new com.nobodiiiii.nexus.zone.ZoneViewChannel(service, session, context.instance));
        context.reopenedZoneClimateBound = true;
    }

    static void catchUpZonePreview(ServerLevel level, net.minecraft.server.level.ServerPlayer observer,
                                   String scope, long epoch, long revision) throws Exception {
        ZoneMountSpec projection = WorldAccess.zoneProjection();
        Context context = context(level);
        if (context == null || projection == null || !projection.scope.equals(scope) || projection.scopeEpoch != epoch
                || revision < 1 || context.writes != null || !ZoneTicketManager.residentsReady(level.getServer()))
            throw new IOException("时区观察端尚未就绪，或预热代次已改变");
        ChunkKey key = new ChunkKey(projection.chunkX, projection.chunkZ);
        Resident<LevelChunk> resident = context.loaded.get(key);
        ChunkStore.Versioned current = context.store.read(key);
        var args = new com.google.gson.JsonObject();
        args.addProperty("scopeId", scope);
        var service = context.openWorldService();
        var registered = service.callZone("zoneScope", args, UUID.randomUUID()).getAsJsonObject();
        if (resident == null || current == null || current.revision != revision || registered.get("scopeEpoch").getAsLong() != epoch
                || !Set.of("CREATING", "DEGRADED").contains(registered.get("state").getAsString()) || !context.instance.equals(registered.get("owner").getAsString()))
            throw new IOException("时区观察端无法追平主区封存修订");
        if ((resident.projection.revision != revision || !resident.chunk.isLightCorrect())
                && applyPublished(context, resident, current, resident.projection.revision != revision))
            ZoneColumnTransition.relight(level, resident.chunk);
        sendZoneColumn(level, resident.chunk, observer);
        Nexus.bridge().diagnostics.put("zonePreviewTerrainSentRevision", revision);
    }

    private static void sendZoneColumn(ServerLevel level, LevelChunk chunk, net.minecraft.server.level.ServerPlayer player) {
        ForgeWorldAdapter.sendColumn(level, chunk, player);
    }

    private static ChunkStore.Versioned zoneTerrain(Context context, ZoneColumnTransition.Basis basis) throws Exception {
        var terrain = context.store.read(basis.column());
        if (terrain == null || terrain.revision != basis.revision()) throw new IOException("时区列的封存修订已变化");
        return terrain;
    }

    private static void loadZoneColumn(Context context, ZoneColumnTransition.Basis basis, long sourceTime) throws Exception {
        ChunkKey key = basis.column();
        var resident = context.loaded.get(key);
        if (resident == null) throw new IOException("时区列已从本地原生投影卸载");
        var level = context.level;
        applyPublished(context, resident, zoneTerrain(context, basis), true);
        ZoneColumnTransition.relight(level, resident.chunk);
        context.objects.unload(key);
        NativeTicks.clear(level, key);
        NativeTicks.apply(level, resident.chunk, context.objects, sourceTime);
        ZoneColumnTransition.discardActors(level, key);
        List<Entity> actors = context.adapter.projectColumn(level, context.objects, key, true,
            context.deferredAnchors, at -> arrowTerrain(context, at));
        if (actors != null) for (Entity actor : actors) {
            var existing = level.getEntity(actor.getUUID());
            if (existing != null && ModernTerrain.retained(existing.getRootVehicle())) continue;
            if (!level.tryAddFreshEntityWithPassengers(actor)) throw new IOException("无法载入时区实体 " + actor.getUUID());
        }
    }

    static void stageZoneTarget(ServerLevel level, net.minecraft.server.level.ServerPlayer observer,
                                String scope, long epoch, long revision, long sourceTime) throws Exception {
        catchUpZonePreview(level, observer, scope, epoch, revision);
        var context = context(level);
        var projection = WorldAccess.zoneProjection();
        var basis = new ZoneColumnTransition.Basis(new ChunkKey(projection.chunkX, projection.chunkZ), revision);
        if (basis.equals(context.zonePrepared)) return;
        context.zoneTickets.setSpecialSimulation(true);
        try {
            for (ChunkKey column : context.zoneTickets.bounds().columns())
                prepareNativeZoneColumn(context, observer, column, column.equals(basis.column()) ? revision : context.store.revision(column), sourceTime);
            context.zonePrepared = basis;
        } catch (Exception failure) {
            context.zoneTickets.setSpecialSimulation(false);
            throw failure;
        }
    }

    static void stageZoneAddition(ServerLevel level, net.minecraft.server.level.ServerPlayer observer,
                                  String scope, long epoch, ChunkKey column, long revision, long sourceTime) throws Exception {
        var context = context(level);
        var projection = WorldAccess.zoneProjection();
        if (context == null || projection == null || !projection.scope.equals(scope) || context.writes == null
            || context.lease.scopeEpoch != epoch || context.zoneTickets.bounds().columns().contains(column))
            throw new IOException("常驻时区写权或新增列已变化");
        var previous = context.zoneTickets.bounds();
        var columns = new LinkedHashSet<>(previous.columns());
        columns.add(column);
        var next = new com.nobodiiiii.nexus.zone.ZoneBounds(columns, previous.minY, previous.maxY);
        context.pausePublication(context.objects);
        context.zoneTickets.updateBounds(next);
        try { prepareNativeZoneColumn(context, observer, column, revision, sourceTime); }
        catch (Exception failure) {
            context.zoneTickets.updateBounds(previous);
            ZoneColumnTransition.discardActors(level, column);
            NativeTicks.clear(level, column);
            throw failure;
        }
    }

    private static void prepareNativeZoneColumn(Context context, net.minecraft.server.level.ServerPlayer observer,
                                                ChunkKey column, long revision, long sourceTime) throws Exception {
        var level = context.level;
        level.getChunk(column.x, column.z);
        awaitZoneEntities(level, observer, column);
        loadZoneColumn(context, new ZoneColumnTransition.Basis(column, revision), sourceTime < 0 ? level.getGameTime() : sourceTime);
        sendZoneColumn(level, context.loaded.get(column).chunk, observer);
    }

    private static void awaitZoneEntities(ServerLevel level, net.minecraft.server.level.ServerPlayer observer, ChunkKey column) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        long packed = ChunkPos.asLong(column.x, column.z);
        while (!level.areEntitiesLoaded(packed)) {
            if (System.nanoTime() >= deadline) throw new IOException("时区目标列的原生实体页预装超时 " + column);
            level.getChunkSource().pollTask();
            settlePrivateTracking(level, observer);
            if (!level.areEntitiesLoaded(packed)) Thread.sleep(1);
        }
    }

    static void startZoneTarget(ServerLevel level, String scope, long epoch, long revision) throws Exception {
        var context = context(level);
        if (context == null || context.zonePrepared == null || context.zonePrepared.revision() != revision)
            throw new IOException("时区原生实例尚未备妥授权列");
        zoneTerrain(context, context.zonePrepared);
        resumeZoneTarget(level, scope, epoch);
    }

    static void pauseZoneTarget(ServerLevel level, String scope) throws Exception {
        var context = context(level);
        var projection = WorldAccess.zoneProjection();
        if (context == null || projection == null || !projection.scope.equals(scope))
            throw new IOException("当前实例不是登记的常驻时区");
        context.pausePublication(context.objects);
    }

    static void resumeZoneTarget(ServerLevel level, String scope, long epoch) throws Exception {
        var context = context(level);
        var projection = WorldAccess.zoneProjection();
        if (context == null || projection == null || !projection.scope.equals(scope))
            throw new IOException("当前实例不是登记的常驻时区");
        var service = context.openWorldService();
        var zone = ZoneColumnTransition.registration(service, scope, null, epoch, "ACTIVE");
        var grant = context.store.lease();
        if (grant.scopeEpoch != epoch || !context.instance.equals(grant.owner))
            throw new IOException("时区原生写权与宿主授权不符");
        context.zoneTickets.drops.columnLease(grant.scopeEpoch);
        var before = context.zoneTickets.bounds();
        var next = com.nobodiiiii.nexus.zone.ZoneBounds.registered(zone, before.minY, before.maxY);
        for (ChunkKey removed : before.columns()) {
            if (next.columns().contains(removed)) continue;
            NativeTicks.clear(level, removed);
            ZoneColumnTransition.discardActors(level, removed);
            context.objects.unload(removed);
        }
        context.zoneTickets.updateBounds(next);
        if (context.writes != null) {
            WorldSession.requireWriter(context.store, context.lease, context.instance);
            return;
        }
        WorldAccess.activateZone();
        context.becomeWriter(grant);
    }

    static void installZoneMain(ServerLevel level, net.minecraft.server.level.ServerPlayer player,
                                String scope, long epoch, ChunkKey column, long revision) throws Exception {
        var context = context(level);
        var basis = new ZoneColumnTransition.Basis(column, revision);
        if (context == null || context.writes != null || !basis.equals(context.zoneSeal))
            throw new IOException("主区没有匹配的原生封存修订");
        var service = context.openWorldService();
        var registration = ZoneColumnTransition.registration(service, scope, column, epoch, "ACTIVE");
        var bounds = com.nobodiiiii.nexus.zone.ZoneBounds.registered(registration, level.getMinBuildHeight(), level.getMaxBuildHeight());
        level.getChunk(column.x, column.z);
        var resident = context.loaded.get(column);
        if (resident == null) throw new IOException("主区中的时区列已从本地投影卸载");
        var terrain = zoneTerrain(context, basis);
        if (context.zoneTickets == null) {
            var channel = new com.nobodiiiii.nexus.zone.ZoneViewChannel(service, System.getProperty("nexus.sessionId"), context.instance);
            context.zoneTickets = ZoneTicketManager.install(level, bounds, false, true, channel);
            context.zoneMirrorScope = scope;
            context.zoneTickets.drops = ModernDrops.columns(level, Paths.get(context.binding.authority), scope, epoch, false,
                registration.get("targetVersion").getAsString());
        } else {
            context.zoneTickets.drops.columnLease(epoch);
            context.zoneTickets.updateBounds(bounds);
        }
        NativeTicks.clear(level, column);
        ZoneColumnTransition.discardActors(level, column);
        context.objects.unload(column);
        applyPublished(context, resident, terrain, true);
        ZoneColumnTransition.relight(level, resident.chunk);
        if (level.players().contains(player)) sendZoneColumn(level, resident.chunk, player);
    }

    static long sealZoneTarget(ServerLevel level, String scope, long epoch, ChunkKey column) throws Exception {
        var context = context(level);
        var projection = WorldAccess.zoneProjection();
        if (context == null || projection == null || !scope.equals(projection.scope) || context.writes == null
            || context.lease.scopeEpoch != epoch || !context.zoneTickets.bounds().columns().contains(column))
            throw new IOException("只有时区权威实例可以封存解锁修订");
        var service = context.openWorldService();
        ZoneColumnTransition.registration(service, scope, column, epoch, "UNLOCKING");
        if (context.zoneTickets.drops != null && !context.zoneTickets.drops.idle()) throw new IOException("请等待掉落物交接完成");
        var resident = context.loaded.get(column);
        if (resident == null) throw new IOException("释放时区时，原生列已卸载");
        ZoneColumnTransition.preflight(level, column);
        context.adapter.capture(level, context.objects, context.lease, Collections.singleton(column));
        NativeTicks.capture(level, resident.chunk, context.objects, context.lease);
        context.runtimeTerrainChanged(column);

        context.pausePublication(context.objects);
        return context.store.revision(column);
    }

    static void verifyZoneMerge(ServerLevel level, String scope, long epoch, ChunkKey column, long revision) throws Exception {
        var context = context(level);
        if (context == null || context.writes != null || !scope.equals(context.zoneMirrorScope) || !context.loaded.containsKey(column))
            throw new IOException("主区原生列尚未冻结并准备解锁");
        var service = context.openWorldService();
        ZoneColumnTransition.registration(service, scope, column, epoch, "UNLOCKING");
        var basis = new ZoneColumnTransition.Basis(column, revision);
        var published = zoneTerrain(context, basis);
        TerrainTransfer.prepare(level, published.chunk, false);
        context.objects.unload(column);
        context.objects.ticks(column);
        context.objects.actors(column);
    }

    static void restoreZoneMain(ServerLevel level, net.minecraft.server.level.ServerPlayer player,
                                String scope, long epoch, ChunkKey column, long revision, long sourceTime, boolean retainZone) throws Exception {
        var context = context(level);
        if (context == null || context.writes != null) throw new IOException("主区回滚必须保持冻结");
        if (!scope.equals(context.zoneMirrorScope)) return;
        var service = context.openWorldService();
        var zone = ZoneColumnTransition.registration(service, scope, retainZone ? null : column, epoch, retainZone ? "ACTIVE" : "ARCHIVED");
        level.getChunk(column.x, column.z);
        awaitZoneEntities(level, player, column);
        if (retainZone) {
            context.zoneTickets.drops.columnLease(epoch);
            context.zoneTickets.updateBounds(com.nobodiiiii.nexus.zone.ZoneBounds.registered(zone, level.getMinBuildHeight(), level.getMaxBuildHeight()));
        }
        else if (context.zoneTickets != null) {
            context.zoneTickets.close();
            context.zoneTickets = null;
        }
        loadZoneColumn(context, new ZoneColumnTransition.Basis(column, revision), sourceTime < 0 ? level.getGameTime() : sourceTime);
        if (level.players().contains(player)) sendZoneColumn(level, context.loaded.get(column).chunk, player);
        if (!retainZone) context.zoneMirrorScope = null;
    }

    static com.google.gson.JsonObject zonePlayerLocation(ServerLevel level, net.minecraft.server.level.ServerPlayer player,
            boolean findSafe, com.google.gson.JsonArray proposed) throws IOException {
        var context = context(level);
        if (context == null || context.zoneTickets == null) throw new IOException("本机没有已安装的时区作用域");
        var position = new com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point(player.getX(), player.getY(), player.getZ()).json();
        if (findSafe) {
            var bounds = proposed == null ? context.zoneTickets.bounds()
                : com.nobodiiiii.nexus.zone.ZoneBounds.read(proposed, level.getMinBuildHeight(), level.getMaxBuildHeight());
            position.add("safe", ZoneColumnTransition.safeMainPosition(level, player, bounds));
        }
        return position;
    }

    static com.google.gson.JsonObject zonePlayerCommand(ServerLevel level, net.minecraft.server.level.ServerPlayer player,
            BridgeFiles.Command command, ZoneObserverSession.InputFence fence) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        if (box != null) return ZoneObserverSession.boxCommand(box, player, command, fence);
        var context = context(level);
        if (context == null || context.zoneTickets == null) throw new IOException("本机没有已安装的时区作用域");
        var projection = WorldAccess.zoneProjection();
        String scope = projection == null ? "main" : projection.scope;
        if (!scope.equals(command.zoneScope)) throw new IOException("原生玩家命令的作用域与本机投影不符");
        var bounds = context.zoneTickets.bounds();
        var service = context.openWorldService();
        return ZoneObserverSession.command(level, player, service, bounds, command, fence);
    }

    static com.google.gson.JsonObject preparedZoneCommand(ServerLevel level, net.minecraft.server.level.ServerPlayer player,
            com.nobodiiiii.nexus.runtime.ZoneHandoffControl.Message message) throws Exception {
        var context = context(level);
        if (context == null || context.zoneTickets == null || !WorldAccess.mayPublish())
            throw new IOException("本机没有活跃的时区作用域");
        var projection = WorldAccess.zoneProjection();
        String scope = projection == null ? "main" : projection.scope;
        var lease = context.lease;
        if (lease == null || !scope.equals(lease.scopeId)) throw new IOException("本机原生租约未就绪");
        return ZoneObserverSession.preparedCommand(level, player, context.zoneTickets.bounds(), scope, lease.scopeEpoch, message);
    }

    static void observeZoneMotion(ServerLevel level, net.minecraft.server.level.ServerPlayer player, ZoneNativeInput.Marker marker) {
        observeZoneMotion(level, player, marker, false);
    }

    static void observeZoneMotion(ServerLevel level, net.minecraft.server.level.ServerPlayer player, ZoneNativeInput.Marker marker, boolean ordered) {
        if (level.dimension() != Level.OVERWORLD || marker.epoch() < 1 || marker.sequence() < 0) return;
        var box = BlockBoxWorldStore.session(level);
        if (box != null) {
            ZoneBoxRuntime.observe(box, player, marker, ordered);
            return;
        }
        Context context = WORLDS.get(level);
        if (context == null || context.zoneTickets == null || context.writes == null) return;
        var projection = WorldAccess.zoneProjection();
        String scope = projection == null ? "main" : projection.scope;
        var bounds = context.zoneTickets.bounds();
        var service = context.openWorldService();
        ZoneObserverSession.observe(player, service, bounds, scope, marker, ordered);
    }

    static void stopping(net.minecraft.server.MinecraftServer stoppingServer) {
        ZoneLocalSession.serverStopping(stoppingServer);
        if (BlockBoxWorldStore.nativeSave(stoppingServer)) {
            WorldAccess.nativeStopping();
            var level = stoppingServer.overworld();
            if (level != null) {
                ZoneCrossInteraction.stopping(level);
                NativeSaveHooks.stopping(level);
                var box = BlockBoxWorldStore.session(level);
                if (box != null && !level.players().isEmpty()) try {
                    ZoneObserverSession.checkpointBox(box, level.players().get(0));
                } catch (Exception failed) { Nexus.bridge().diagnostics.put("zoneBoxSaveError", failed.toString()); }
            }
            ZoneServerWake.stopped(stoppingServer);
            return;
        }
        WorldAccess.nativeStopping();
        if (!stoppingServer.isDedicatedServer()) ZoneCrossInteraction.stopping(stoppingServer.overworld());
        if (BlockBoxWorldStore.hasSessions()) NativeSaveHooks.stopping(stoppingServer.overworld());
        ZoneServerWake.stopped(stoppingServer);
        synchronized (WORLDS) {
            // The primary checkpoint reads entities and scheduled ticks from
            // every writable dimension. IdentityHashMap has no close order.
            var primary = WORLDS.get(stoppingServer.overworld());
            if (primary != null) {
                try { saveRestart(primary, true); }
                catch (Exception error) { primary.saveFailed(error); }
            }
            for (Map.Entry<ServerLevel, Context> entry : WORLDS.entrySet()) {
                if (entry.getKey().getServer() != stoppingServer) continue;
                Context context = entry.getValue();
                try { context.flush(); }
                catch (Exception error) { context.saveFailed(error); }
                finally {
                    if (context.writes != null) {
                        try { context.writes.close(); } catch (IOException error) { context.saveFailed(error); }
                        context.writes = null;
                    }
                }
            }
        }
    }

    static void stopped(net.minecraft.server.MinecraftServer stoppingServer) {
        TerrainGeneration.close(stoppingServer.overworld());
        ZoneEntry.close(stoppingServer);
        ZoneWorld.detach(stoppingServer.overworld());
        if (BlockBoxWorldStore.nativeSave(stoppingServer)) {
            var server = stoppingServer;
            boolean projection = WorldAccess.zoneProjection() != null;
            BlockBoxWorldStore.stopNative(server);
            if (!projection) ZoneLocalSession.serverStopped(server);
            try { closeContexts(server, projection); }
            finally {
                if (projection) ZoneNativeStorage.closeStopped(server);
                WorldAccess.nativeStopped();
                if (projection) Nexus.bridge().heartbeat();
            }
            return;
        }
        if (stoppingServer.isDedicatedServer()) return;
        var server = stoppingServer;
        var inventory = BlockBoxWorldStore.session(server.overworld());
        // Even without terrain, an unarchived lease still identifies the player store.
        if (inventory != null && inventory.inventoryOnly()) BlockBoxWorldStore.stopNative(server);
        boolean projection = WorldAccess.zoneProjection() != null;
        WorldAccess.nativeStopping();
        try {
            if (projection) WorldService.closeRemoteTerrain(AutoRuntime.remote());
            else ZoneLocalSession.serverStopped(stoppingServer);
            closeContexts(stoppingServer, projection);
        } finally {
            if (projection) ZoneNativeStorage.closeStopped(stoppingServer);
            WorldAccess.nativeStopped();
            if (projection) Nexus.bridge().heartbeat();
        }
    }

    private static void closeContexts(MinecraftServer server, boolean projection) {
        String mounted = projection ? null : System.getProperty("nexus.ipcAuthority");
        ZoneCrossInteraction.stopped(server);
        ZoneTicketManager.stopped(server);
        if (AutoRuntime.managed()) System.setProperty("nexus.saveMounted", "false");
        Nexus.bridge().worldStopped();
        AutoRuntime.worldStopped();
        Nexus.instance.resetWorld();
        closeTerrainContexts(server, !projection, mounted);
    }

    static void detachStreamingForBox(MinecraftServer server) {
        closeTerrainContexts(server, false, null);
    }

    private static void closeTerrainContexts(MinecraftServer server, boolean releaseAuthority, String mounted) {
        WorldSession closingSession=null;
        Path closingAuthority=mounted == null || mounted.isEmpty() ? null : Paths.get(mounted);
        synchronized (WORLDS) {
            for (Iterator<Map.Entry<ServerLevel, Context>> it = WORLDS.entrySet().iterator(); it.hasNext();) {
                Map.Entry<ServerLevel, Context> entry = it.next();
                if (entry.getKey().getServer() != server) continue;
                Context each = entry.getValue();
                if (each.primary()) closingSession = each.session;
                closingAuthority = Paths.get(each.binding.authority);
                if (each.writes != null) {
                    try { each.flush(); } catch (Exception error) { each.saveFailed(error); }
                    try { each.writes.close(); } catch (IOException error) { each.saveFailed(error); }
                    each.writes = null;
                }
                each.witness.close();
                each.reads.close();
                try { each.saves.close(); }
                catch (IOException error) { Nexus.bridge().diagnostics.put("savedWorldError", error.toString()); }
                WorldExtras.forgetCarry(EnvironmentTransfer.carryPath(closingAuthority, each.instance));
                it.remove();
            }
        }
        if (closingAuthority != null && releaseAuthority) try { WorldService.release(closingAuthority); }
        catch (java.io.UncheckedIOException error) { Nexus.bridge().diagnostics.put("savedWorldError", error.toString()); }
        if (closingSession != null) try { closingSession.close(); }
        catch (IOException error) { Nexus.bridge().diagnostics.put("zoneCloseError", error.toString()); }
    }
}
