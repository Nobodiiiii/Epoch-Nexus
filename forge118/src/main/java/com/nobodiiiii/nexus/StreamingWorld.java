package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;

import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.core.BlockPos;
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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;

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

    private static final String PROJECTION = "NexusTerrainProjection";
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

    private static boolean reusable(Context context, Projection projection, long revision, CompoundTag terrain) throws IOException {
        return projection != null && ProjectionCache.reusable(projection.worldId, context.binding.worldId,
                projection.revision, revision, projection.cacheStamp, ProjectionCache.stamp(Nexus.class))
                && !TerrainTransfer.cachedBlockEntitiesRequireValidation(terrain);
    }

    private static final class LoadFailure extends RuntimeException {
        LoadFailure(Throwable cause) { super("Epoch Nexus refused unsafe terrain loading", cause); }
    }
    private static final class Context extends TerrainSession<LevelChunk> {
        final ServerLevel level;
        final Path world;
        final WorldBinding binding;
        WorldSession session;
        volatile WorldObjects objects;
        final Set<ChunkKey> invalidPrivateCache=ConcurrentHashMap.newKeySet();
        final Set<ChunkKey> pendingPoiRepair=ConcurrentHashMap.newKeySet();
        final NativeDynamics.Evidence actorProof=new NativeDynamics.Evidence();
        final NativeArrowAnchors.Deferred deferredAnchors=new NativeArrowAnchors.Deferred();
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
                var views = new com.nobodiiiii.nexus.zone.ZoneViewChannel(WorldService.open(Paths.get(binding.authority), binding.worldId),
                    System.getProperty("nexus.sessionId"), instance);
                zoneTickets = ZoneTicketManager.install(level, zone.bounds, true, false, views);
            } else if (reopenedZone != null && !reopenedZone.get("state").getAsString().equals("CREATING")) {
                int x = reopenedZone.get("minChunkX").getAsInt(), z = reopenedZone.get("minChunkZ").getAsInt();
                ChunkKey column = new ChunkKey(x, z);
                zoneSeal = new ZoneColumnTransition.Basis(column, store.revision(column));
                zoneMirrorScope = "zone:" + reopenedZone.get("zoneId").getAsString();
                zoneTickets = ZoneTicketManager.install(level, com.nobodiiiii.nexus.zone.ZoneBounds.registered(reopenedZone, level.getMinBuildHeight(), level.getMaxBuildHeight()), false, true, null);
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

        private ChunkStore openStore() throws IOException {
            ZoneMountSpec zone = WorldAccess.zoneProjection();
            if (zone != null) return openStore(zone.scope);
            if (!AutoRuntime.managed()) {
                var service = WorldService.open(Paths.get(binding.authority), binding.worldId);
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

        @Override public void saveFailed(Exception error) {
            String detail = error.toString();
            long now = System.currentTimeMillis();
            try {
                Nexus.bridge().diagnostics.put("lastSharedSaveError", detail);
                Nexus.bridge().diagnostics.put("lastSharedSaveErrorAt", now);
            } catch (RuntimeException ignored) {}
            if (detail.equals(lastSaveError) && now - saveWarningAt < 30000) return;
            lastSaveError = detail; saveWarningAt = now;
            System.err.println("[Epoch Nexus] Shared save failed; a later save can retry");
            error.printStackTrace();
            if (player != null) {
                String message = "Nexus：共享保存失败，稍后保存将重试；保存成功前无法切换版本。";
                player.sendMessage(new net.minecraft.network.chat.TextComponent(message), net.minecraft.Util.NIL_UUID);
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


    static void worldOpened(net.minecraftforge.event.world.WorldEvent.Load event) {
        if (!(event.getWorld() instanceof ServerLevel level) || level.dimension() != Level.OVERWORLD) return;
        if (BlockBoxWorldStore.openNative(level)) {
            WorldAccess.nativeStarted();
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
        if (level == null || !ZoneTicketManager.hasZone(level) && !ZoneTicketManager.hasBox(level) && !AutoRuntime.managed()) return true;
        var client = Minecraft.getInstance();
        if (client.player != null) client.player.displayClientMessage(NexusScreen.text("epoch_nexus.gui.lan_active"), false);
        return false;
    }

    static void disableForLan(MinecraftServer server) {
        if (!WORLDS.containsKey(server.overworld())) return;
        stopping(new ServerStoppingEvent(server));
        stopped(new ServerStoppedEvent(server));
    }

    static boolean enabled(ServerLevel level) {
        return net.minecraftforge.fml.loading.FMLEnvironment.dist == net.minecraftforge.api.distmarker.Dist.CLIENT
            && level.getServer() instanceof net.minecraft.client.server.IntegratedServer integrated
            && !integrated.isPublished() && !BlockBoxWorldStore.nativeSave(level.getServer());
    }

    private static Context context(ServerLevel level) {
        if (!enabled(level)) return null;
        synchronized (WORLDS) {
            Context context = WORLDS.get(level);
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

    /** Keep native light out of vanilla's queue until the authority revision is rechecked. */
    static void deferCachedLighting(CompoundTag tag) {
        CompoundTag saved = new CompoundTag();
        saved.putBoolean("valid", tag.getBoolean("isLightOn"));
        net.minecraft.nbt.ListTag lights = new net.minecraft.nbt.ListTag();
        for (net.minecraft.nbt.Tag value : tag.getList("sections", 10)) {
            CompoundTag section = (CompoundTag) value, copy = new CompoundTag();
            copy.putByte("Y", section.getByte("Y"));
            for (String name : new String[]{"BlockLight", "SkyLight"}) {
                if (section.contains(name, 7)) copy.put(name, section.get(name));
                section.remove(name);
            }
            lights.add(copy);
        }
        saved.put("sections", lights); tag.put(CACHED_LIGHT, saved); tag.putBoolean("isLightOn", false);
    }

    private static void restoreCachedLighting(ServerLevel level, LevelChunk chunk, CompoundTag saved) {
        if (!saved.getBoolean("valid")) return;
        level.getChunkSource().getLightEngine().retainData(chunk.getPos(), true);
        for (net.minecraft.nbt.Tag value : saved.getList("sections", 10)) {
            CompoundTag section = (CompoundTag) value;
            net.minecraft.core.SectionPos pos = net.minecraft.core.SectionPos.of(chunk.getPos(), section.getByte("Y"));
            if (section.contains("BlockLight", 7)) level.getChunkSource().getLightEngine().queueSectionData(
                    net.minecraft.world.level.LightLayer.BLOCK, pos, new net.minecraft.world.level.chunk.DataLayer(section.getByteArray("BlockLight")), true);
            if (section.contains("SkyLight", 7)) level.getChunkSource().getLightEngine().queueSectionData(
                    net.minecraft.world.level.LightLayer.SKY, pos, new net.minecraft.world.level.chunk.DataLayer(section.getByteArray("SkyLight")), true);
        }
        chunk.setLightCorrect(true);
    }

    /** Called only for scheduleChunkLoad, never for the native save path's blocking existence read. */
    public static CompletableFuture<Optional<CompoundTag>> loading(CompletableFuture<Optional<CompoundTag>> nativeRead,
            ServerLevel level, ChunkPos pos) {
        if (projectionDraining(level)) return nativeRead;
        Context context = context(level); if (context == null) return nativeRead;
        ChunkKey key = new ChunkKey(pos.x, pos.z);
        try {
            if (!level.getServer().isSameThread()) throw new IOException("Native load scheduling left server thread");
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
                net.minecraft.nbt.Tag nativeStructures=null;
                if(context.invalidPrivateCache.contains(key)) {
                    nativeStructures=nativeTag.map(root->root.get("structures")).orElse(null);
                    nativeTag=Optional.empty();
                }
                if (nativeTag.isPresent()) {
                    String raw = nativeTag.get().getString(PROJECTION);
                    if (raw.length() > 4 * 1024 * 1024) throw new IOException("Oversized chunk projection");
                    Projection saved = raw.isEmpty() ? null : JSON.fromJson(raw, Projection.class);
                    if (reusable(context, saved, context.store.revision(key), nativeTag.get())) {
                        deferCachedLighting(nativeTag.get()); return nativeTag;
                    }
                }
                ChunkStore.Versioned canonical = context.store.read(key);
                if (canonical == null) return nativeTag;
                context.incoming.put(key, canonical);
                // An absent native file must not start a second version's terrain generator.
                CompoundTag tag = nativeTag.orElseGet(CompoundTag::new);
                if(nativeStructures!=null)tag.put("structures",nativeStructures.copy());
                tag.putString("Status", "minecraft:full"); tag.putInt("xPos", pos.x); tag.putInt("zPos", pos.z);
                tag.putBoolean("isLightOn", false);
                for (net.minecraft.nbt.Tag section : tag.getList("sections", 10)) {
                    ((CompoundTag)section).remove("BlockLight"); ((CompoundTag)section).remove("SkyLight");
                }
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

    public static CompoundTag loadingSync(CompoundTag nativeTag, ServerLevel level, ChunkPos pos) {
        try { return loading(CompletableFuture.completedFuture(Optional.ofNullable(nativeTag)), level, pos).get(30, TimeUnit.SECONDS).orElse(null); }
        catch (Exception error) { throw new LoadFailure(error); }
    }

    public static void objectTags(ServerLevel world, ChunkPos pos, CompoundTag tag) {
        if (projectionDraining(world)) return;
        if (ZoneTicketManager.stripMirrorObjects(world, pos, tag)) return;
        Context context = context(world);
        if (context == null) return;
        try {
            ChunkKey key = new ChunkKey(pos.x, pos.z);
            if (context.invalidPrivateCache.contains(key)) {
                tag.remove("block_ticks");
                tag.remove("fluid_ticks");
            }
            NativeTicks.nativeTags(world, context.objects, key, tag);
        } catch (Exception failure) {
            if (!WorldAccess.discardProjectionRead(failure)) throw new LoadFailure(failure);
        }
    }

    private static java.lang.reflect.Field entityManager;
    private static java.lang.reflect.Field entityManagerField() throws IOException {
        if(entityManager==null) {
            for(java.lang.reflect.Field field:ServerLevel.class.getDeclaredFields())
                if(field.getType()==net.minecraft.world.level.entity.PersistentEntitySectionManager.class) {
                    field.setAccessible(true); entityManager=field; break;
                }
            if(entityManager==null) throw new IOException("Missing native entity manager");
        }
        return entityManager;
    }

    static void settlePrivateTracking(ServerLevel world,net.minecraft.server.level.ServerPlayer player) throws Exception {
        ((net.minecraft.world.level.entity.PersistentEntitySectionManager<?>)entityManagerField().get(world)).tick();
        world.getChunkSource().move(player);
        // This vanilla getter drains the lazy player-distance tracker normally first used by natural spawning.
        world.getChunkSource().chunkMap.getDistanceManager().getNaturalSpawnChunkCount();
    }
    public static net.minecraft.world.level.entity.ChunkEntities<?> objectLoad(net.minecraft.world.level.entity.ChunkEntities<?> nativePage,Object manager) {
        try {
            entityManagerField();
            for (Context context:new ArrayList<>(WORLDS.values())) if(entityManager.get(context.level)==manager) {
                ChunkPos pos=nativePage.getPos();
                if (projectionDraining(context.level) || !ZoneTicketManager.canTick(context.level, pos.toLong()))
                    return new net.minecraft.world.level.entity.ChunkEntities<>(pos, Collections.emptyList());
                ChunkKey key=new ChunkKey(pos.x,pos.z);
                List<net.minecraft.world.entity.Entity> roots=NativeDynamics.projected(context.level,context.objects,key,
                        null,context.deferredAnchors,at->arrowTerrain(context,at));
                if(roots==null && context.invalidPrivateCache.contains(key)) roots=Collections.emptyList();
                if(roots!=null) {
                    List<net.minecraft.world.entity.Entity> all=new ArrayList<>();
                    for(net.minecraft.world.entity.Entity root:roots) root.getSelfAndPassengers().forEach(all::add);
                    return new net.minecraft.world.level.entity.ChunkEntities<>(pos,all);
                }
            }
            return nativePage;
        } catch (Exception failed) {
            if (WorldAccess.discardProjectionRead(failed))
                return new net.minecraft.world.level.entity.ChunkEntities<>(nativePage.getPos(), Collections.emptyList());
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
                (actor,admitted)->NativeDynamics.project(context.level,actor,null,admitted),pageBudget);
    }

    public static void objectSave(ServerLevel level,net.minecraft.world.level.entity.ChunkEntities<?> nativePage) {
        if (projectionDraining(level) || !ZoneTicketManager.canTick(level, nativePage.getPos().toLong())) return;
        Context context=WORLDS.get(level); if(context==null || context.writes==null) return;
        ChunkPos pos=nativePage.getPos(); ChunkKey key=new ChunkKey(pos.x,pos.z);
        try {
            List<?> entities=nativePage.getEntities().collect(java.util.stream.Collectors.toList());
            NativeDynamics.writeActors(context.objects,context.actorProof,key,NativeDynamics.captured(entities),context.lease);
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
            CompoundTag cachedLight = tag.getCompound(CACHED_LIGHT); tag.remove(CACHED_LIGHT);
            boolean quarantined=context.invalidPrivateCache.contains(key);
            ChunkStore.Versioned canonical = context.incoming.remove(key);
            if (context.detached.containsKey(key)) {
                context.flushKey(key); canonical = context.store.read(key);
            }
            Projection projection = null;
            if (!quarantined && tag.contains(PROJECTION, 8)) {
                String text = tag.getString(PROJECTION);
                if (text.length() > 4 * 1024 * 1024) throw new IOException("Oversized chunk projection");
                projection = JSON.fromJson(text, Projection.class);
                if (projection == null || !context.binding.worldId.equals(projection.worldId) || projection.revision < 0)
                    throw new IOException("Native chunk belongs to a different world");
            }
            if (chunk != null && reusable(context, projection, context.store.revision(key), tag)) {
                restoreCachedLighting(level, chunk, cachedLight);
                context.projections.put(chunk, projection); context.nativeCacheHits++;
                return new ImposterProtoChunk(chunk, false);
            }
            long latestRevision = context.store.revision(key);
            if(quarantined && latestRevision==0) return new ProtoChunk(pos,net.minecraft.world.level.chunk.UpgradeData.EMPTY,level,level.registryAccess().registryOrThrow(net.minecraft.core.Registry.BIOME_REGISTRY),null);
            ChunkStore.Versioned refreshed = canonical != null && canonical.revision == latestRevision ? canonical : context.store.read(key);
            if (canonical != null && refreshed == null) throw new IOException("Committed chunk disappeared during loading");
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

            if (!WorldAccess.closing()) repairPrivatePoi(context,chunk,key);
                if (context.writes != null) context.changed.add(key);
            }
            // Native files are caches. Record only acknowledged revision; pending edits stay queued.
            // Reload always resolves authority, and unload retains pending data independently.
            if (context.writes!=null) NativeTicks.capture(context.level,chunk,context.objects,context.lease);
            context.nativeSaved(chunk, projection, () -> NativeSections.evidence(tag, context.level.getMinSection(), context.level.getMaxSection())); tag.putString(PROJECTION, JSON.toJson(savedProjection(context, projection, new ChunkKey(chunk.getPos().x, chunk.getPos().z)))); return tag;
        } catch (Exception error) { tag.remove(PROJECTION); context.saveFailed(error); return tag; }
    }

    public static net.minecraft.world.level.block.state.BlockState blockChanged(net.minecraft.world.level.block.state.BlockState previous,
            LevelChunk chunk, net.minecraft.core.BlockPos pos, net.minecraft.world.level.block.state.BlockState next) {
        if (previous != null && previous != next && chunk.getLevel() instanceof ServerLevel) {
            Context context = WORLDS.get((ServerLevel)chunk.getLevel());
            if (context != null && context.writes != null && !context.applying) {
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
        chunk.setUnsaved(false);
        return false;
    }

    public static void rejectFallback(Throwable failure) {
        if (WorldAccess.discardProjectionRead(failure)) return;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof LoadFailure)
            throw new net.minecraft.ReportedException(net.minecraft.CrashReport.forThrowable(
                    new IllegalStateException("Authority chunk could not be restored; refusing regeneration", cause), "Epoch Nexus terrain load"));
    }

    static void loaded(ChunkEvent.Load event) {
        if (!(event.getWorld() instanceof ServerLevel level) || !(event.getChunk() instanceof LevelChunk chunk)) return;
        if (projectionDraining(level)) return;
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
                level.getChunkSource().getLightEngine().lightChunk(chunk, false);
            }
            context.loaded.put(key, new Resident<>(chunk, projection));
            context.deferredAnchors.terrainLoaded(key);

            if (!WorldAccess.closing()) repairPrivatePoi(context,chunk,key);
            if (context.writes != null && projection.revision == 0 && ZoneTicketManager.canTick(level, chunk.getPos().toLong()))
                context.changed.add(key);
        } catch (Exception error) {
            if (WorldAccess.discardProjectionRead(error)) return;
            context.failure = error;
            throw new LoadFailure(error);
        }
    }

    static void unloaded(ChunkEvent.Unload event) {
        if (!(event.getWorld() instanceof ServerLevel level) || !(event.getChunk() instanceof LevelChunk chunk)) return;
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

    static void checkpointInteraction(ServerLevel level, net.minecraft.server.level.ServerPlayer player, java.util.UUID loan, boolean returning) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        if (box != null) {
            ZoneObserverSession.checkpointBox(box, player, loan, returning);
            return;
        }
        var context = context(level);
        if (context == null || context.lease == null || context.lease.scopeId == null)
            throw new IOException("时区交互缺少区块写权凭据");
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
        ZoneObserverSession.checkpointInteraction(player, service, context.lease, loan, returning);
    }

    static void flushInteraction(ServerLevel level, BlockPos position) throws Exception {
        if (BlockBoxWorldStore.session(level) != null) {
            level.save(null, true, false);
            return;
        }
        var context = context(level);
        if (context == null || context.writes == null || !ZoneTicketManager.ownsPosition(level, position))
            throw new IOException("时区交互目标的持久化写权已失效");
        var key = new ChunkKey(position.getX() >> 4, position.getZ() >> 4);
        context.runtimeTerrainChanged(key);
        NativeDynamics.captureLoaded(level, context.objects, context.lease, java.util.List.of(key), context.actorProof);
        context.objects.flush(context.lease);
        context.flush();
    }

    static void tick(ServerLevel level) throws Exception {
        Context context = context(level);
        if (context == null) {
            if (BlockBoxWorldStore.session(level) != null)
                ZoneBoxRuntime.tick(level, level.players().isEmpty() ? null : level.players().get(0));
            return;
        }
        ZoneCrossInteraction.tick(level);
        ZoneObserverSession.followSharedView(level);
        if (context.zoneTickets != null && context.lease != null && context.lease.scopeId != null) {
            context.zoneTickets.tickMirrors(context.store, key -> zoneEntityRevision(context, key),
                (key, basis, revision, terrain) -> installZoneMirror(context, key, basis, revision, terrain),
                column -> {
                    if (!ZoneTicketManager.canTick(level, column.getPos().toLong()))
                        for (var player : level.getChunkSource().chunkMap.getPlayers(column.getPos(), false))
                            sendZoneColumn(level, column, player);
                }, ZoneFramePresenter.prewarmFocus());
            context.zoneTickets.confineEntities();
        }
        if (!context.level.getServer().getPlayerList().getPlayers().isEmpty()) context.player = (net.minecraft.server.level.ServerPlayer)context.level.getServer().getPlayerList().getPlayers().get(0);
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
        ZoneLightBoundary.seed(latest.chunk, context.level.dimensionType().hasSkyLight(), (layer, section, data) -> light.queueSectionData(layer, section, data, false));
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

    static void playerSaved(net.minecraftforge.event.entity.player.PlayerEvent.SaveToFile event) {
        if (!(event.getPlayer() instanceof net.minecraft.server.level.ServerPlayer)) return;
        net.minecraft.server.level.ServerPlayer player = (net.minecraft.server.level.ServerPlayer)event.getPlayer();
        if (!ZoneObserverSession.permitsSimulation(player)) return;
        Context context = WORLDS.get(player.getLevel());
        if (context == null) return;
        context.player = player;
        try { saveRestart(context); }
        catch (Exception error) { context.saveFailed(error); }
    }

    static void worldSaved(net.minecraftforge.event.world.WorldEvent.Save event) {
        if (!(event.getWorld() instanceof ServerLevel)) return;
        Context context = WORLDS.get((ServerLevel)event.getWorld());
        if (context == null) return;
        try {
            net.minecraft.server.MinecraftServer server = context.level.getServer();
            if (Level.END.equals(context.level.dimension()) && WorldAccess.mayPublish() && !DragonFightTransfer.waiting(server))
                DragonFightTransfer.remember(server, NativeDragonFight.capture(context.level));
            saveRestart(context);
        }
        catch (Exception error) { context.saveFailed(error); }
    }

    private static void saveRestart(Context context) throws Exception {
        if (!WorldAccess.mayPublish() || !context.primary() || context.writes == null || context.failure != null || context.restart != null)
            return;
        if (context.lease.scopeId == null && (context.player == null || !ZoneObserverSession.permitsSimulation(context.player))) return;
        ChunkStore.Lease owner = context.store.lease();
        if (context.lease.epoch != owner.epoch || context.lease.scopeEpoch != owner.scopeEpoch
            || !context.instance.equals(owner.owner)) return;
        if (owner.scopeId != null) {
            for (Context each:dimensions(context)) {
                if (each.writes == null) continue;
                NativeDynamics.captureLoaded(each.level,each.objects,each.lease,each.loaded.keySet(),each.actorProof);
                for (Resident<LevelChunk> resident:each.loaded.values())
                    if (ZoneTicketManager.canTick(each.level, resident.chunk.getPos().toLong()))
                        NativeTicks.capture(each.level,resident.chunk,each.objects,each.lease);
                each.objects.flush(each.lease);
                each.flush();
            }
            var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
            ZoneObserverSession.checkpoint(context.level.getServer(), service, owner);
            service.callZone("zoneCheckpointScope", ZoneObserverSession.checkpointBasis(owner), UUID.randomUUID());
            return;
        }
        net.minecraft.server.MinecraftServer server=context.level.getServer();
        List<net.minecraft.server.level.ServerPlayer> participants=server.getPlayerList().getPlayers();
        if (participants.size()==1) context.player=participants.get(0);
        Snapshot snapshot = Nexus.instance.captureRecovery(server, context.player);
        for (Context each:dimensions(context)) {
            NativeDynamics.captureLoaded(each.level,each.objects,each.lease,each.loaded.keySet(),each.actorProof);
            for (Resident<LevelChunk> resident:each.loaded.values()) NativeTicks.capture(each.level,resident.chunk,each.objects,each.lease);
            each.objects.flush(each.lease);
            each.flush();
        }
        context.saves.submit(snapshot, context.binding, context.lease, context.store.checkpoint(context.lease));
    }


    static void verifyImport(ServerLevel level, Path snapshot) throws Exception {
        Context context = context(level);
        if (context == null) throw new IOException("Missing world authority");
        if (context.writes != null) throw new IOException("Cannot overwrite a running authority writer");
        context.imported = context.saves.verify(snapshot, context.binding, context.store, snapshot.equals(context.restart));
    }

    private static void repairPrivatePoi(Context context,LevelChunk chunk,ChunkKey key) {
        if(!context.pendingPoiRepair.remove(key)) return;
        PoiManager manager=context.level.getPoiManager();
        Set<BlockPos> present=new HashSet<>();
        manager.getInChunk(type->true,chunk.getPos(),PoiManager.Occupancy.ANY).forEach(record->present.add(record.getPos()));
        BlockPos.MutableBlockPos cursor=new BlockPos.MutableBlockPos();
        for(int i=0;i<chunk.getSectionsCount();i++) {
            LevelChunkSection section=chunk.getSection(i);
            if(!section.maybeHas(state->PoiType.forState(state).isPresent())) continue;
            int bottom=chunk.getSectionYFromSectionIndex(i)*16;
            for(int y=0;y<16;y++) for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                var type=PoiType.forState(section.getBlockState(x,y,z));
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

    static long projectedRevision(ServerLevel level,LevelChunk chunk) {
        Context context=context(level);
        Projection projection=context.projections.get(chunk);
        return projection==null ? 0 : projection.revision;
    }

    /** Run on the frozen native server thread: one admitted AOI column, no vanilla simulation tick. */


    private static boolean applyPublished(Context context,Resident<LevelChunk> resident,ChunkStore.Versioned latest,boolean force) throws Exception {
        TerrainTransfer.Prepared prepared=TerrainTransfer.prepare(context.level,latest.chunk);
        boolean needsLight=force || !resident.chunk.isLightCorrect();
        context.applying=true;
        try {
            if(force || !resident.chunk.getBlockEntitiesPos().isEmpty() || !prepared.entities.isEmpty()) {
                TerrainTransfer.apply(context.level,resident.chunk,prepared);
                context.terrainConversions++; needsLight=true;
            } else {
                int changed=applyNativeDifferences(resident.chunk,prepared);
                if (changed != 0) context.terrainConversions++;
                if(changed==2) {
                    net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(resident.chunk,ChunkStatus.FULL.heightmapsAfter());
                    resident.chunk.setLightCorrect(false);
                    needsLight=true;
                }
                if(changed!=0) resident.chunk.setUnsaved(true);
            }
        } finally { context.applying=false; }
        resident.projection.revision=latest.revision; resident.projection.residual=prepared.residual();
        resident.projection.format=prepared.cacheStamp; resident.projection.cacheStamp=resident.projection.format;
        context.witness.admit(new ChunkKey(resident.chunk.getPos().x,resident.chunk.getPos().z),resident.chunk,resident.projection);
        return needsLight;
    }

    /** Convert only actual cell differences inside the target's supported height interval.
     * Returns 2 for block changes, 1 for biome-only changes and 0 for an identical native projection.
     * Block entities and speculative direct mutations take the complete native restore path.
     */
    static int applyNativeDifferences(LevelChunk chunk,TerrainTransfer.Prepared target) {
        int min=target.source.y0, end=min+target.source.sizeY, result=0, i=0;
        for(int y=min;y<end;y++) {
            LevelChunkSection section=chunk.getSection(chunk.getSectionIndex(y));
            for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                var wanted=target.cells[i++];
                if(section.getBlockState(x,y&15,z)!=wanted) {
                    section.setBlockState(x,y&15,z,wanted);
                    result=2;
                }
            }
        }
        for(int y=min>>2;y<end>>2;y++) {
            LevelChunkSection section=chunk.getSection(chunk.getSectionIndex(y*4));
            for(int z=0;z<4;z++) for(int x=0;x<4;x++) {
                int cell=((y-(min>>2))*16+z*4)*16+x*4;
                var wanted=target.biomes.get(target.appliedBiomes[cell]);
                if(!section.getNoiseBiome(x,y&3,z).equals(wanted)) {
                    section.getBiomes().set(x,y&3,z,wanted);
                    if(result==0) result=1;
                }
            }
        }
        return result;
    }


    static void prepareRecovery(ServerLevel level, Snapshot snapshot) throws Exception {
        Context context = context(level);
        if (context == null || context(level.getServer().overworld()).imported == null)
            throw new IOException("Missing verified local checkpoint");
        level.getChunk(snapshot.minChunkX(), snapshot.minChunkZ());
        for (Context each : dimensions(context)) reconcile(each);
        for (Context each : dimensions(context)) {
            NativeDynamics.reconcileActors(each.level, each.objects, each.loaded.keySet(), null, each.deferredAnchors,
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
            NativeDynamics.captureLoaded(level, context.objects, context.lease, Collections.singleton(key), context.actorProof);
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

        saveRestart(context);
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
        var context = context(level.getServer().overworld());
        try {
            if (WorldAccess.zoneProjection() != null)
                ZoneObserverSession.joined(level, player);
            else if (context != null && context.reopenedZone != null)
                ZoneObserverSession.restoreMain(level, player, WorldService.open(Paths.get(context.binding.authority), context.binding.worldId));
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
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
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket(
            chunk, level.getChunkSource().getLightEngine(), null, null, true));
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
        List<Entity> actors = NativeDynamics.projected(level, context.objects, key, context.actorProof,
            context.deferredAnchors, at -> arrowTerrain(context, at));
        if (actors != null) for (Entity actor : actors)
            if (!level.tryAddFreshEntityWithPassengers(actor)) throw new IOException("无法载入时区实体 " + actor.getUUID());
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
        var zone = ZoneColumnTransition.registration(service, scope, null, epoch, "ACTIVE");
        var grant = context.store.lease();
        if (grant.scopeEpoch != epoch || !context.instance.equals(grant.owner))
            throw new IOException("时区原生写权与宿主授权不符");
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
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
        } else context.zoneTickets.updateBounds(bounds);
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
        ZoneColumnTransition.registration(service, scope, column, epoch, "UNLOCKING");
        var resident = context.loaded.get(column);
        if (resident == null) throw new IOException("释放时区时，原生列已卸载");
        ZoneColumnTransition.preflight(level, column);
        NativeDynamics.captureLoaded(level, context.objects, context.lease, Collections.singleton(column), context.actorProof);
        NativeTicks.capture(level, resident.chunk, context.objects, context.lease);
        context.runtimeTerrainChanged(column);

        context.pausePublication(context.objects);
        return context.store.revision(column);
    }

    static void verifyZoneMerge(ServerLevel level, String scope, long epoch, ChunkKey column, long revision) throws Exception {
        var context = context(level);
        if (context == null || context.writes != null || !scope.equals(context.zoneMirrorScope) || !context.loaded.containsKey(column))
            throw new IOException("主区原生列尚未冻结并准备解锁");
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
        var zone = ZoneColumnTransition.registration(service, scope, retainZone ? null : column, epoch, retainZone ? "ACTIVE" : "ARCHIVED");
        level.getChunk(column.x, column.z);
        awaitZoneEntities(level, player, column);
        if (retainZone) context.zoneTickets.updateBounds(com.nobodiiiii.nexus.zone.ZoneBounds.registered(zone, level.getMinBuildHeight(), level.getMaxBuildHeight()));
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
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
        var service = WorldService.open(Paths.get(context.binding.authority), context.binding.worldId);
        ZoneObserverSession.observe(player, service, bounds, scope, marker, ordered);
    }

    static void stopping(ServerStoppingEvent event) {
        if (BlockBoxWorldStore.nativeSave(event.getServer())) {
            WorldAccess.nativeStopping();
            var level = event.getServer().overworld();
            if (level != null) {
                ZoneCrossInteraction.stopping(level);
                var box = BlockBoxWorldStore.session(level);
                if (box != null && !level.players().isEmpty()) try {
                    ZoneObserverSession.checkpointBox(box, level.players().get(0), null, false);
                } catch (Exception failed) { Nexus.bridge().diagnostics.put("zoneBoxSaveError", failed.toString()); }
            }
            ZoneServerWake.stopped(event.getServer());
            return;
        }
        WorldAccess.nativeStopping();
        if (!event.getServer().isDedicatedServer()) ZoneCrossInteraction.stopping(event.getServer().overworld());
        ZoneServerWake.stopped(event.getServer());
        synchronized (WORLDS) {
            for (Map.Entry<ServerLevel, Context> entry : WORLDS.entrySet()) {
                if (entry.getKey().getServer() != event.getServer()) continue;
                Context context = entry.getValue();
                try {

                    saveRestart(context);
                    context.flush();
                } catch (Exception error) { context.saveFailed(error); }
                finally {
                    if (context.writes != null) {
                        try { context.writes.close(); } catch (IOException error) { context.saveFailed(error); }
                        context.writes = null;
                    }
                }
            }
        }
    }

    static void stopped(ServerStoppedEvent event) {
        if (BlockBoxWorldStore.nativeSave(event.getServer())) {
            var server = event.getServer();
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
        if (event.getServer().isDedicatedServer()) return;
        boolean projection = WorldAccess.zoneProjection() != null;
        WorldAccess.nativeStopping();
        try {
            if (projection) WorldService.closeRemoteTerrain(AutoRuntime.remote());
            else ZoneLocalSession.serverStopped(event.getServer());
            closeContexts(event.getServer(), projection);
        } finally {
            if (projection) ZoneNativeStorage.closeStopped(event.getServer());
            WorldAccess.nativeStopped();
            if (projection) Nexus.bridge().heartbeat();
        }
    }

    private static void closeContexts(MinecraftServer server, boolean projection) {
        ZoneCrossInteraction.stopped(server);
        ZoneTicketManager.stopped(server);
        if (AutoRuntime.managed()) System.setProperty("nexus.saveMounted", "false");
        Nexus.bridge().worldStopped();
        AutoRuntime.worldStopped();
        Nexus.instance.resetWorld();
        closeTerrainContexts(server, !projection);
    }

    static void detachStreamingForBox(MinecraftServer server) {
        closeTerrainContexts(server, false);
    }

    private static void closeTerrainContexts(MinecraftServer server, boolean releaseAuthority) {
        WorldSession closingSession=null; Path closingAuthority=null;
        synchronized (WORLDS) {
            for (Iterator<Map.Entry<ServerLevel, Context>> it = WORLDS.entrySet().iterator(); it.hasNext();) {
                Map.Entry<ServerLevel, Context> entry = it.next();
                if (entry.getKey().getServer() != server) continue;
                Context each = entry.getValue();
                if (each.primary()) closingSession = each.session;
                closingAuthority = Paths.get(each.binding.authority);
                each.reads.close();
                if (each.writes != null) {
                    try { each.writes.close(); } catch (IOException error) { each.saveFailed(error); }
                    each.writes = null;
                }
                each.witness.close();
                try { each.saves.close(); }
                catch (IOException error) { Nexus.bridge().diagnostics.put("savedWorldError", error.toString()); }
                WorldExtras.forgetCarry(EnvironmentTransfer.carryPath(closingAuthority, each.instance));
                it.remove();
            }
        }
        if (closingAuthority != null && releaseAuthority) WorldService.release(closingAuthority);
        if (closingSession != null) try { closingSession.close(); }
        catch (IOException error) { Nexus.bridge().diagnostics.put("zoneCloseError", error.toString()); }
    }
}
