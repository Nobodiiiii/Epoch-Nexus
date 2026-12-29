package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.lang.annotation.Annotation;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.io.IOException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;
import java.util.function.Consumer;

/** Holds native residency separately from the right to run a column's native ticks. */
public final class ZoneTicketManager implements AutoCloseable {
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeTickFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeMutationFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeTileLookupFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeTileTickFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeSchedulerFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeHeightmapFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeChunkLoad {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeChunkSave {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeContainerLookupFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeEntityFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeLightTracking {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeFeedback {}

    private static final TicketType<ChunkPos> RESIDENT = TicketType.create("nexus_zone_resident", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<ChunkPos> PREPARE = TicketType.create("nexus_zone_prepare", Comparator.comparingLong(ChunkPos::toLong));
    static boolean ownsTicket(TicketType<?> type) { return type==RESIDENT || type==PREPARE; }

    private static final ConcurrentHashMap<MinecraftServer, ZoneTicketManager> SCOPES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<MinecraftServer, ZoneClimate> PREVIEW_CLIMATE = new ConcurrentHashMap<>();
    private final ServerLevel level;
    private final boolean special;
    private volatile ZoneBounds bounds;
    private final Map<Entity, Vec3> startingPositions = new IdentityHashMap<>();
    private volatile boolean simulating;
    ModernDrops drops;

    static ModernDrops drops(ServerLevel level) {
        var manager = SCOPES.get(level.getServer());
        return manager != null && level == manager.level ? manager.drops : null;
    }
    private ZoneClimate climate;
    private ZoneMirrorRefresh mirrors;

    private ZoneTicketManager(ServerLevel level, ZoneBounds bounds, boolean special, boolean simulating) {
        this.level = level;
        this.bounds = bounds;
        this.special = special;
        this.simulating = simulating;
    }

    static ZoneTicketManager install(ServerLevel level, ChunkPos center, boolean special, boolean simulating, ZoneViewChannel channel) {
        return install(level, new ZoneBounds(center.x, center.x + 1, center.z, center.z + 1,
            level.getMinBuildHeight(), level.getMaxBuildHeight()), special, simulating, channel);
    }

    static ZoneTicketManager install(ServerLevel level, ZoneBounds bounds, boolean special, boolean simulating, ZoneViewChannel channel) {
        if (level.dimension() != Level.OVERWORLD || !level.getServer().isSameThread())
            throw new IllegalStateException("Zone residency requires the overworld server thread");
        requireWorldFences();
        if (!hasFence(ChunkMap.class, NativeChunkLoad.class) || !hasFence(ChunkSerializer.class, NativeChunkSave.class))
            throw new IllegalStateException("缺少原生区块读取或保存挂接，无法启动时区投影");
        ZoneTicketManager manager = new ZoneTicketManager(level, bounds, special, simulating);
        if (SCOPES.putIfAbsent(level.getServer(), manager) != null) throw new IllegalStateException("Zone residency already installed");
        try {
            manager.replaceTickets(Set.of(), manager.tickets(bounds, simulating));
            if (ZoneClimate.ENABLED && channel != null) manager.climate = new ZoneClimate(level, special, channel);
            if (!special) stopMainPreview(level.getServer());
        } catch (RuntimeException | Error failure) {
            try { manager.close(); }
            catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        return manager;
    }

    static boolean inspectFences() {
        Hook.PICK_ITEM.bound(hasFence(BlockState.class,ModernPick.Bound.class));
        Hook.LIGHT_TRACKING.bound(hasFence(ChunkHolder.class, NativeLightTracking.class));
        if (Features.FEEDBACK_SOUND || Features.FEEDBACK_EVENT)
            Hook.FEEDBACK.bound(hasFence(net.minecraft.server.players.PlayerList.class, NativeFeedback.class));
        else Hook.FEEDBACK.disabled();
        // Inspect every binding, including when an earlier one is missing.
        return Hook.BLOCK_TICK.bound(hasFence(ServerLevel.class, NativeTickFence.class))
            & Hook.ENTITY_TICK.bound(hasFence(ServerLevel.class, NativeEntityFence.class))
            & Hook.MUTATION.bound(hasFence(LevelChunk.class, NativeMutationFence.class))
            & Hook.TILE_LOOKUP.bound(hasFence(LevelChunk.class, NativeTileLookupFence.class))
            & tileTickFenced()
            & Hook.CONTAINER.bound(hasFence(HopperBlockEntity.class, NativeContainerLookupFence.class));
    }

    private static boolean tileTickFenced() {
        return Hook.TILE_TICK.bound(hasFence(LevelChunk.class, NativeTileTickFence.class)
            && Arrays.stream(LevelChunk.class.getDeclaredClasses())
                .anyMatch(type -> TickingBlockEntity.class.isAssignableFrom(type) && hasFence(type, NativeTileTickFence.class)));
    }

    public static void requireWorldFences() {
        ModernPlatform.checkCapabilities();
        if (!inspectFences()) {
            if (!tileTickFenced())
                throw new IllegalStateException("缺少方块实体逐格写权检查，无法挂载时区 (LevelChunk.isTicking / BlockEntityTicker.tick)");
            throw new IllegalStateException("Zone residency requires the native column, entity and block-entity fences");
        }
        if (!hasFence(ServerLevel.class, NativeSchedulerFence.class))
            throw new IllegalStateException("缺少方块或流体计划刻迁移保护，无法挂载时区 (LevelTicks.tick)");
        if (!hasFence(ChunkSerializer.class, NativeHeightmapFence.class))
            throw new IllegalStateException("缺少原生高度图重建保护，无法挂载时区 (Heightmap.primeHeightmaps)");
    }

    // canTick is also used for internal ownership reads. Only count the transformed game call.
    public static void nativeTickEntered() { Hook.BLOCK_TICK.entered(); }

    static boolean hasFence(Class<?> owner, Class<? extends Annotation> fence) {
        return Arrays.stream(owner.getDeclaredMethods()).anyMatch(method -> method.isAnnotationPresent(fence));
    }

    /** Native tick ranges still apply. Neighbor residency grants no simulation right. */
    public static boolean canTick(ServerLevel level, long column) {
        var box = BlockBoxWorldStore.session(level);
        if (box != null && !box.archived()) {
            var manifest = box.manifest();
            int cx = ChunkPos.getX(column), cz = ChunkPos.getZ(column);
            if (manifest.bounds().wholeColumnAt(cx,cz))
                return !WorldAccess.closing() && manifest.ticksWholeColumn(box.special(),cx,cz);
            // A plot ticket reaches adjacent columns too. Keep their native
            // queues intact until a real material binding grants simulation.
            if (TerrainGeneration.remoteStorage(box,cx,cz) && box.materialColumn(cx,cz)==null
                    && !manifest.bounds().ownsColumn(cx,cz)) return false;
        }
        return columnPermits(level, column);
    }

    private static long columnAt(BlockPos pos) {
        return ChunkPos.asLong(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()));
    }

    /** LayerLightSectionStorage.updateSectionStatus allocates light for a section and
     * its 26 neighbours. Anywhere foreign ownership can alter light (boundary or interior
     * foreign columns, plus recently released columns), the client cannot reconstruct those
     * layers from local block changes alone, including changes in an empty column. */
    public static boolean borderOnlyLight(LevelChunk chunk) {
        Hook.LIGHT_TRACKING.entered();
        if (!(chunk.getLevel() instanceof ServerLevel level)) return true;
        if (!ModernOptics.needsFullLightBroadcast(level, chunk)) return true;
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.WORLD_BOUNDARY_LIGHT_QUERIES.hit();
        return false;
    }

    private static boolean columnPermits(ServerLevel level, long column) {
        if (SCOPES.isEmpty()) return true;
        ZoneTicketManager scope = SCOPES.get(level.getServer());
        if (scope == null) return true;
        return scope.simulating && (!scope.special || !WorldAccess.closing())
            && ((level == scope.level && scope.bounds.ownsColumn(ChunkPos.getX(column), ChunkPos.getZ(column))) == scope.special);
    }

    static boolean ownsColumn(boolean special, boolean overworld, long center, long column) {
        return (overworld && column == center) == special;
    }

    static boolean hasZone(ServerLevel level) {
        if (SCOPES.isEmpty()) return false;
        MinecraftServer server = level.getServer();
        ZoneTicketManager manager = server == null ? null : SCOPES.get(server);
        return manager != null && manager.level == level;
    }

    static boolean stripMirrorObjects(ServerLevel level, ChunkPos position, CompoundTag tag) {
        // An Anvil projection is persistent, including proxy balances and local scheduled work.
        // Only a disposable streaming mirror can discard these tags.
        if (!hasZone(level) || canTick(level, position.toLong())) return false;
        tag.remove("block_ticks");
        tag.remove("fluid_ticks");
        tag.remove("block_entities");
        tag.remove("PostProcessing");
        return true;
    }

    public static boolean canMutate(LevelChunk chunk, BlockPos position, BlockState state) {
        Hook.MUTATION.entered();
        if (SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions() || !(chunk.getLevel() instanceof ServerLevel level)) return true;
        var box = BlockBoxWorldStore.session(level);
        // A projection is local cache storage. It cannot be material for a native
        // placement or a reason to transfer ownership of another position.
        if (box != null && state.getBlock() instanceof ZoneProxyBlock) {
            Count.WORLD_PROXY_DENIED.hit();
            Count.WORLD_WRITE_DENIED.hit();
            return false;
        }
        // The next instruction dispatches a foreign request. It must return the
        // owner's result before any local chunk code can run.
        if (box != null && !box.owns(position) && !box.permitsWrite(position)
                && ModernTerrain.canForwardChunk(chunk, position)) return true;
        boolean allowed = box == null ? columnPermits(level, columnAt(position)) : box.singleBlocks().canMutate(position, state);
        if (!allowed) {
            Count.WORLD_GUARD_DENIED.hit();
            Count.WORLD_WRITE_DENIED.hit();
        }
        return allowed;
    }

    public static boolean canReadTile(LevelChunk chunk, BlockPos position, LevelChunk.EntityCreationType mode) {
        Hook.TILE_LOOKUP.entered();
        if (!ModernTerrain.nativeCallback(chunk,position)) return false;
        if (SCOPES.isEmpty() || !(chunk.getLevel() instanceof ServerLevel level)) return true;
        return mode == LevelChunk.EntityCreationType.IMMEDIATE ? canEditTile(level, position) : nativeStorage(level,position);
    }

    static boolean nativeStorage(ServerLevel level, BlockPos position) {
        var box = BlockBoxWorldStore.session(level);
        return box != null && !box.archived() ? box.nativeStorage(position) : columnPermits(level,columnAt(position));
    }

    public static boolean canTickTile(LevelChunk chunk, BlockPos position) {
        return SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions()
            || !(chunk.getLevel() instanceof ServerLevel level) || canEditTile(level, position);
    }

    /** A chunk's ticking range alone does not grant write access to every cell in it. */
    public static boolean canRunTicker(Level level, BlockPos position) {
        if (!(level instanceof ServerLevel server)) return true;
        Hook.TILE_TICK.entered();
        return SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions() || canEditTile(server, position);
    }

    public static boolean canReadContainer(Level level, double x, double y, double z) {
        Hook.CONTAINER.entered();
        return SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions() || !(level instanceof ServerLevel server)
            || canEditTile(server, new BlockPos(Mth.floor(x), Mth.floor(y), Mth.floor(z)));
    }

    static boolean canEditTile(ServerLevel level, BlockPos position) {
        var box = BlockBoxWorldStore.session(level);
        return box == null ? columnPermits(level, columnAt(position)) : box.permitsWrite(position);
    }

    static boolean ownsPosition(ServerLevel level, BlockPos position) {
        var box = BlockBoxWorldStore.session(level);
        return box != null && !box.archived() ? box.owns(position) : columnPermits(level, columnAt(position));
    }

    static boolean controlsClient(MinecraftServer server) {
        return server != null && (SCOPES.containsKey(server) || hasBox(server.overworld()));
    }

    static boolean hasBox(ServerLevel level) {
        var box = BlockBoxWorldStore.session(level);
        return box != null && !box.archived();
    }

    static boolean clientOwns(MinecraftServer server, BlockPos position) {
        ZoneTicketManager scope = server == null ? null : SCOPES.get(server);
        if (scope == null && server != null && BlockBoxWorldStore.hasSessions()) {
            var box = BlockBoxWorldStore.session(server.overworld());
            if (box != null && !box.archived()) {
                var level = net.minecraft.client.Minecraft.getInstance().level;
                return level!=null && box.owns(level,position);
            }
        }
        return scope == null || scope.bounds.owns(position.getX(), position.getZ()) == scope.special;
    }

    public static net.minecraft.world.level.block.state.BlockState sealedBlock(net.minecraft.world.level.BlockGetter world,
                                                                                BlockPos position) {
        return remoteMechanicCell(world, position) ? net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState()
            : world.getBlockState(position);
    }

    public static net.minecraft.world.level.block.state.BlockState isolatedBlock(net.minecraft.world.level.BlockGetter world,
                                                                                  BlockPos position) {
        return remoteMechanicCell(world, position) ? net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
            : world.getBlockState(position);
    }

    public static net.minecraft.world.level.material.FluidState sealedFluid(net.minecraft.world.level.BlockGetter world,
                                                                            BlockPos position) {
        return remoteMechanicCell(world, position) ? net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState()
            : world.getFluidState(position);
    }

    public static boolean remoteMechanicCell(net.minecraft.world.level.BlockGetter world, BlockPos position) {
        // Disposable streaming mirrors contain real foreign blocks. Native boxes
        // resolve each position at the public read instead.
        return world instanceof ServerLevel level && hasZone(level) && !hasBox(level)
            && !ownsPosition(level, position);
    }

    static boolean rejectBlockUse(ServerPlayer player, BlockHitResult hit) {
        if (!blockUseBlocked(player, hit)) return false;
        Count.BLOCK_USE_DENIED.hit();
        return true;
    }

    private static boolean blockUseBlocked(ServerPlayer player, BlockHitResult hit) {
        if (!(player.getCommandSenderWorld() instanceof ServerLevel level)) return false;
        var box = BlockBoxWorldStore.session(level);
        if (box != null && !box.archived()) {
            if (ZoneCrossInteraction.action(player, hit.getBlockPos())) return false;
            if (!ZoneObserverSession.permitsSimulation(player)) return true;
            if (BlockBoxGuards.permitsWrite(level, hit.getBlockPos())) return false;
            if (box.owns(hit.getBlockPos())) return true;
            return !localBoxPlacement(player, InteractionHand.MAIN_HAND, hit, box::owns)
                && !localBoxPlacement(player, InteractionHand.OFF_HAND, hit, box::owns);
        }
        if (!BlockBoxGuards.permitsWrite(level, hit.getBlockPos())) return true;
        if (!hasZone(level)) return false;
        if (ZoneCrossInteraction.action(player, hit.getBlockPos())) return !ownsPosition(level, hit.getBlockPos());
        return !ZoneObserverSession.permitsSimulation(player) || !ownsPosition(level, player.blockPosition())
                || !ownsPosition(level, hit.getBlockPos());
    }

    static boolean rejectPlacement(net.minecraft.world.entity.player.Player player, InteractionHand hand, BlockHitResult hit,
                                   java.util.function.Predicate<BlockPos> owns) {
        if (player instanceof ServerPlayer owner && (ZoneItemUse.splitting(player,hand,hit)
                || ZoneCrossInteraction.placing(owner,hand,hit.getBlockPos()))) return false;
        var stack = player.getItemInHand(hand);
        var server = player.getServer();
        boolean box = server != null && hasBox(server.overworld());
        return stack.getItem() instanceof BlockItem
            && ((!box && !owns.test(hit.getBlockPos())) || !owns.test(placementCell(player, hand, hit)));
    }

    static boolean localBoxPlacement(Player player, InteractionHand hand, BlockHitResult hit, java.util.function.Predicate<BlockPos> owns) {
        return player.getItemInHand(hand).getItem() instanceof BlockItem && owns.test(placementCell(player, hand, hit));
    }

    static BlockPos placementCell(Player player, InteractionHand hand, BlockHitResult hit) {
        return new BlockPlaceContext(player, hand, player.getItemInHand(hand), hit).getClickedPos();
    }

    static boolean rejectPickup(ServerPlayer player, net.minecraft.world.entity.item.ItemEntity item) {
        if (player.getCommandSenderWorld() instanceof ServerLevel level && ZoneCrossInteraction.pickupDuringUse(player,item,level)) {
            var drops=ModernDrops.current(level);
            return drops==null || drops.frozen(item) || !ownsPosition(level,item.blockPosition());
        }
        return rejectEntityInteraction(player,item);
    }

    static boolean rejectEntityInteraction(ServerPlayer player, Entity target) {
        if (!entityInteractionBlocked(player, target)) return false;
        Count.ACTOR_INTERACTION_DENIED.hit();
        return true;
    }

    private static boolean entityInteractionBlocked(ServerPlayer player, Entity target) {
        if (target instanceof net.minecraft.world.entity.item.ItemEntity item && player.getCommandSenderWorld() instanceof ServerLevel level) {
            var drops = ModernDrops.current(level);
            if (drops != null && (drops.frozen(item) || !ownsPosition(level, item.blockPosition()))) return true;
            if (ZoneCrossInteraction.pickingUp(player, item)) return false;
        }
        return !ZoneCrossInteraction.action(player, target) && !ZoneObserverSession.permitsSimulation(player) || !ZoneObserverSession.permitsSimulation(target)
            || !acceptsAttack(player, target);
    }

    static boolean acceptsAttack(Entity source, Entity target) {
        if (!(target.getCommandSenderWorld() instanceof ServerLevel level) || !hasZone(level)) return true;
        return (ownsPosition(level, target.getRootVehicle().blockPosition()) || ModernTerrain.nativeMob(target))
            && (source == null || ZoneCrossInteraction.action(source, target) || ModernTerrain.nativeMob(source)
                || ownsPosition(level, source.getRootVehicle().blockPosition()));
    }

    void confineEntities() {
        for (var entry : startingPositions.entrySet()) {
            Entity carrier = entry.getKey();
            if (carrier.isRemoved() || carrier.isPassenger()) continue;
            Vec3 from = entry.getValue(), to = carrier.position();
            if (com.nobodiiiii.nexus.zone.ZoneCrossingSweep.crossings(bounds, from.x, from.z, to.x, to.z).isEmpty()) continue;
            Vec3 offset = from.subtract(to);
            carrier.getSelfAndPassengers().forEach(member -> {
                Vec3 position = member.position().add(offset);
                member.setPos(position.x, position.y, position.z);
            });
            carrier.setDeltaMovement(Vec3.ZERO);
            carrier.getIndirectPassengers().forEach(member -> {
                if (member instanceof ServerPlayer player && player.connection != null)
                    player.connection.send(new net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket(carrier));
            });
        }
        startingPositions.clear();
    }

    static void boundaryDetonate(ServerLevel level, Explosion explosion, List<BlockPos> blocks, List<Entity> entities) {
        if (BlockBoxWorldStore.hasSessions()) {
            var center = ModernPlatform.center(explosion);
            BlockBoxGuards.filterExplosion(level, new BlockPos(Mth.floor(center.x), Mth.floor(center.y), Mth.floor(center.z)), blocks);
        }
        if (!hasZone(level)) return;
        var origin = ModernPlatform.center(explosion);
        boolean owned = ownsPosition(level, new BlockPos(Mth.floor(origin.x), Mth.floor(origin.y), Mth.floor(origin.z)));
        blocks.removeIf(pos -> !owned || !ownsPosition(level, pos));
        entities.removeIf(entity -> !owned || !ownsPosition(level, entity.getRootVehicle().blockPosition())
            || !ZoneObserverSession.permitsSimulation(entity));
    }

    public static boolean canTickEntity(ServerLevel level, Entity carrier) {
        Hook.ENTITY_TICK.entered();
        // A borrowed interaction runs on the target even when the player's feet
        // are in another column. ServerPlayer.tick gates the individual operations.
        if (carrier instanceof ServerPlayer player && ZoneCrossInteraction.proxy(player)
                && ZoneObserverSession.observes(player)) return true;
        if ((!SCOPES.isEmpty() || BlockBoxWorldStore.hasSessions()) && ModernTerrain.creature(carrier)
                && (hasZone(level) || hasBox(level))) {
            var manager = SCOPES.get(level.getServer());
            if (manager != null && !manager.simulating || WorldAccess.closing()) return false;
            var box = BlockBoxWorldStore.session(level);
            var pos = carrier.blockPosition();
            boolean active = box != null && !box.archived();
            boolean local = active ? box.owns(pos) : columnPermits(level, columnAt(pos));
            if (active && local && !box.permitsWrite(pos)) return false;
            return ModernTerrain.ready(level,carrier,local);
        }
        if ((BlockBoxWorldStore.hasSessions() || !SCOPES.isEmpty()) && ModernDrops.stock(carrier)) {
            var box = BlockBoxWorldStore.session(level);
            var item = (net.minecraft.world.entity.item.ItemEntity) carrier;
            if (box != null && !box.archived()) {
                var bounds = box.manifest().bounds();
                boolean plot = box.special() && MovingPlots.localColumn(level, bounds, item.getBlockX() >> 4, item.getBlockZ() >> 4);
                return (plot ? !box.drops().frozen(item) : box.drops().watch(item, bounds))
                    && box.permitsWrite(item.blockPosition());
            }
            var scope = SCOPES.get(level.getServer());
            if (scope != null && scope.level == level && scope.drops != null && scope.simulating)
                return scope.drops.watch(item, scope.bounds) && (!scope.special || !WorldAccess.closing());
        }
        // Non-living native entities have no handoff. Leave them in their own save while a
        // different version owns the column. A native mob and its vehicle stay together.
        if (BlockBoxWorldStore.hasSessions() && !(carrier instanceof Player)) {
            var box = BlockBoxWorldStore.session(level);
            if (box != null && !box.archived() && !ModernTerrain.retained(carrier.getRootVehicle())) {
                var pos = carrier.blockPosition();
                if (WorldAccess.closing() || !box.owns(pos) || !box.permitsWrite(pos)
                    || box.special() && !box.live()) return false;
            }
        }
        if (SCOPES.isEmpty()) return true;
        if (!ZoneObserverSession.permitsSimulation(carrier)) return false;
        boolean owns = canTick(level, carrier.chunkPosition().toLong());
        ZoneTicketManager manager = SCOPES.get(level.getServer());
        if (owns && manager != null && manager.level == level && !(carrier instanceof Player))
            manager.startingPositions.putIfAbsent(carrier, carrier.position());
        return owns;
    }

    void tickMirrors(ChunkStore store, ToLongFunction<ChunkKey> revision, ZoneMirrorRefresh.Install install,
                     Consumer<LevelChunk> publish, ChunkKey focus) {
        if (!simulating || store.scopeId() == null) return;
        if (mirrors == null) {
            mirrors = new ZoneMirrorRefresh(new ArrayList<>(special ? bounds.rim() : bounds.columns()));
        }
        mirrors.prioritize(focus);
        mirrors.tick(store, revision, install, publish);
    }

    public static boolean canReadSignal(Object world, BlockPos position) {
        return !(world instanceof ServerLevel level) || canEditTile(level, position);
    }

    static boolean canSpawn(LevelAccessor level, double x, double y, double z) {
        if (SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions() || !(level instanceof ServerLevelAccessor accessor)) return true;
        return ownsPosition(accessor.getLevel(), new BlockPos(Mth.floor(x),Mth.floor(y),Mth.floor(z)));
    }

    static boolean canJoin(Level level, Entity entity, boolean fromDisk) {
        if ((!SCOPES.isEmpty() || BlockBoxWorldStore.hasSessions()) && level instanceof ServerLevel server
                && ModernTerrain.creature(entity) && (hasZone(server) || hasBox(server))) {
            if (ModernTerrain.nativeMob(entity)) return true;
            var box = BlockBoxWorldStore.session(server);
            if (!ownsPosition(server,entity.blockPosition())
                && !(fromDisk && box != null && !box.archived())) return false;
            return ModernTerrain.mark(entity);
        }
        if ((!SCOPES.isEmpty() || BlockBoxWorldStore.hasSessions()) && level instanceof ServerLevel server
            && ModernDrops.stock(entity) && server.getServer().isSameThread()) {
            var drops = ModernDrops.current(server);
            if (drops != null) {
                var box = BlockBoxWorldStore.session(server);
                var scope = SCOPES.get(server.getServer());
                if (box != null && !box.archived() || scope != null && scope.simulating) {
                    drops.watch((net.minecraft.world.entity.item.ItemEntity)entity,
                        box != null && !box.archived() ? box.manifest().bounds() : scope.bounds);
                    return true;
                }
            }
        }
        return SCOPES.isEmpty() || !(level instanceof ServerLevel server) || entity instanceof Player
            || fromDisk && ModernTerrain.retained(entity.getRootVehicle())
            || canTick(server, entity.getRootVehicle().chunkPosition().toLong());
    }

    static void stopped(MinecraftServer server) {
        ZoneTicketManager manager = SCOPES.remove(server);

        if (manager != null && manager.mirrors != null) manager.mirrors.close();




        if (manager != null && manager.climate != null) manager.climate.stop(false);
        stopMainPreview(server);
        ZoneObserverSession.stopped(server);
    }

    static void startMainPreview(ServerLevel level, ZoneViewChannel channel) {
        if (!ZoneClimate.ENABLED) return;
        PREVIEW_CLIMATE.computeIfAbsent(level.getServer(), server -> new ZoneClimate(level, false, channel));
    }

    static void stopMainPreview(MinecraftServer server) {
        ZoneClimate climate = PREVIEW_CLIMATE.remove(server);
        if (climate != null) climate.stop(false);
    }

    static void tickEnvironment(MinecraftServer server) {
        if (SCOPES.isEmpty() && PREVIEW_CLIMATE.isEmpty()) return;
        ZoneTicketManager manager = SCOPES.get(server);
        ZoneClimate climate = manager == null ? PREVIEW_CLIMATE.get(server) : manager.climate;
        if (climate != null) climate.tick();
    }

    void bindClimate(ZoneViewChannel channel) {
        if (!ZoneClimate.ENABLED) return;
        if (climate != null) climate.stop(false);
        climate = new ZoneClimate(level, special, channel);
    }

    static boolean spawnReady(int generated, int expected, MinecraftServer server) {
        var projection = WorldAccess.zoneProjection();
        if (projection == null) return generated == expected;
        if (WorldAccess.abortSpawnWait(Nexus.bridge())) return true;
        if (!projection.bounds.isBlockBox()) return residentsReady(server);
        // Native boxes install their own tickets, including the one-block exterior collar.
        var box = BlockBoxWorldStore.session(server.overworld());
        return box != null && box.special() && !box.archived() && box.nativeReady();
    }

    static boolean residentsReady(MinecraftServer server) {
        ZoneTicketManager manager = SCOPES.get(server);
        if (manager == null || !manager.special) return false;
        ServerChunkCache cache = manager.level.getChunkSource();
        for (Ticket ticket : manager.tickets(manager.bounds, manager.simulating))
            if (cache.getChunkNow(ticket.column.x, ticket.column.z) == null) return false;
        return true;
    }

    void setSpecialSimulation(boolean enabled) {
        if (!special || !level.getServer().isSameThread() || SCOPES.get(level.getServer()) != this)
            throw new IllegalStateException("Missing resident special projection");
        if (simulating == enabled) return;
        replaceTickets(tickets(bounds, simulating), tickets(bounds, enabled));
        simulating = enabled;
    }

    ZoneBounds bounds() { return bounds; }

    static void prepareSource(ServerLevel level, ChunkPos column, boolean add) {
        if (add) level.getChunkSource().addRegionTicket(PREPARE, column, 2, column, true);
        else level.getChunkSource().removeRegionTicket(PREPARE, column, 2, column, true);
    }

    void updateBounds(ZoneBounds next) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Zone residency requires the server thread");
        if (bounds.columns().equals(next.columns())) return;
        replaceTickets(tickets(bounds, simulating), tickets(next, simulating));
        bounds = next;
        if (mirrors != null) {
            mirrors.close();
            mirrors = null;
        }
    }

    private record Ticket(ChunkPos column, boolean ticking) {
        int distance() { return ticking ? 2 : 0; }
    }

    private Set<Ticket> tickets(ZoneBounds shape, boolean running) {
        Set<Ticket> result = new LinkedHashSet<>();
        for (ChunkKey column : shape.columns()) result.add(new Ticket(new ChunkPos(column.x, column.z), special && running));
        for (ChunkKey column : shape.rim()) result.add(new Ticket(new ChunkPos(column.x, column.z), false));
        return result;
    }

    private void replaceTickets(Set<Ticket> old, Set<Ticket> next) {
        ServerChunkCache cache = level.getChunkSource();
        for (Ticket ticket : next) if (!old.contains(ticket))
            cache.addRegionTicket(RESIDENT, ticket.column, ticket.distance(), ticket.column, ticket.ticking);
        for (Ticket ticket : old) if (!next.contains(ticket))
            cache.removeRegionTicket(RESIDENT, ticket.column, ticket.distance(), ticket.column, ticket.ticking);
    }

    @Override public void close() {
        MinecraftServer server = level.getServer();
        if (!server.isSameThread()) throw new IllegalStateException("Zone residency requires the server thread");
        if (SCOPES.get(server) != this) return;
        try { replaceTickets(tickets(bounds, simulating), Set.of()); }
        finally {
            SCOPES.remove(server, this);

            if (mirrors != null) mirrors.close();




            if (climate != null) climate.stop(true);
        }
    }
}
