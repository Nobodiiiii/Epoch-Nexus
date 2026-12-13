package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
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
    public @interface NativeContainerLookupFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeEntityFence {}

    private static final TicketType<ChunkPos> RESIDENT = TicketType.create("nexus_zone_resident", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<ChunkPos> PREPARE = TicketType.create("nexus_zone_prepare", Comparator.comparingLong(ChunkPos::toLong));
    private static final ConcurrentHashMap<MinecraftServer, ZoneTicketManager> SCOPES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<MinecraftServer, ZoneClimate> PREVIEW_CLIMATE = new ConcurrentHashMap<>();
    private final ServerLevel level;
    private final boolean special;
    private volatile ZoneBounds bounds;
    private final Map<Entity, Vec3> startingPositions = new IdentityHashMap<>();
    private volatile boolean simulating;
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
        if (!hasFence(ServerLevel.class, NativeTickFence.class) || !hasFence(ServerLevel.class, NativeEntityFence.class)
            || !hasFence(LevelChunk.class, NativeMutationFence.class) || !hasFence(LevelChunk.class, NativeTileLookupFence.class)
            || !hasFence(LevelChunk.class, NativeTileTickFence.class) || !hasFence(HopperBlockEntity.class, NativeContainerLookupFence.class))
            throw new IllegalStateException("Zone residency requires the native column, entity and block-entity fences");
        ZoneTicketManager manager = new ZoneTicketManager(level, bounds, special, simulating);
        if (SCOPES.putIfAbsent(level.getServer(), manager) != null) throw new IllegalStateException("Zone residency already installed");
        try {
            manager.replaceTickets(Set.of(), manager.tickets(bounds, simulating));
            if (channel != null) manager.climate = new ZoneClimate(level, special, channel);
            if (!special) stopMainPreview(level.getServer());
        } catch (RuntimeException | Error failure) {
            try { manager.close(); }
            catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        return manager;
    }

    static boolean hasFence(Class<?> owner, Class<? extends Annotation> fence) {
        return Arrays.stream(owner.getDeclaredMethods()).anyMatch(method -> method.isAnnotationPresent(fence));
    }

    /** Native tick ranges still apply. Neighbor residency grants no simulation right. */
    public static boolean canTick(ServerLevel level, long column) {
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
        if (canTick(level, position.toLong())) return false;
        tag.remove("block_ticks");
        tag.remove("fluid_ticks");
        tag.remove("block_entities");
        tag.remove("PostProcessing");
        return true;
    }

    public static boolean canMutate(LevelChunk chunk, BlockPos position) {
        return SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions()
            || !(chunk.getLevel() instanceof ServerLevel level) || canEditTile(level, position);
    }

    public static boolean canReadTile(LevelChunk chunk, BlockPos position, LevelChunk.EntityCreationType mode) {
        if (SCOPES.isEmpty() || !(chunk.getLevel() instanceof ServerLevel level)) return true;
        return mode == LevelChunk.EntityCreationType.IMMEDIATE ? canEditTile(level, position) : ownsPosition(level, position);
    }

    public static boolean canTickTile(LevelChunk chunk, BlockPos position) {
        return canMutate(chunk, position);
    }

    public static boolean canReadContainer(Level level, double x, double y, double z) {
        return SCOPES.isEmpty() && !BlockBoxWorldStore.hasSessions() || !(level instanceof ServerLevel server)
            || canEditTile(server, new BlockPos(Mth.floor(x), Mth.floor(y), Mth.floor(z)));
    }

    static boolean canEditTile(ServerLevel level, BlockPos position) {
        if (BlockBoxWorldStore.hasSessions() && BlockBoxWorldStore.session(level) != null)
            return BlockBoxGuards.permitsWrite(level, position);
        return ownsPosition(level, position);
    }

    static boolean ownsPosition(ServerLevel level, BlockPos position) {
        if (BlockBoxWorldStore.hasSessions()) {
            var box = BlockBoxWorldStore.session(level);
            if (box != null && !box.archived()) return box.owns(position);
        }
        return canTick(level, ChunkPos.asLong(SectionPos.blockToSectionCoord(position.getX()), SectionPos.blockToSectionCoord(position.getZ())));
    }

    static boolean controlsClient(MinecraftServer server) {
        return server != null && (SCOPES.containsKey(server) || hasBox(server.overworld()));
    }

    static boolean hasBox(ServerLevel level) {
        var box = level == null || !BlockBoxWorldStore.hasSessions() ? null : BlockBoxWorldStore.session(level);
        return box != null && !box.archived();
    }

    static boolean clientOwns(MinecraftServer server, BlockPos position) {
        ZoneTicketManager scope = server == null ? null : SCOPES.get(server);
        if (scope == null && server != null && hasBox(server.overworld())) return ownsPosition(server.overworld(), position);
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

    private static boolean remoteMechanicCell(net.minecraft.world.level.BlockGetter world, BlockPos position) {
        return world instanceof ServerLevel level && (!BlockBoxGuards.permitsWrite(level, position)
            || hasZone(level) && !ownsPosition(level, position));
    }

    static boolean rejectBlockUse(ServerPlayer player, BlockHitResult hit) {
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

    static boolean rejectEntityInteraction(ServerPlayer player, Entity target) {
        return !ZoneCrossInteraction.action(player, target) && !ZoneObserverSession.permitsSimulation(player) || !ZoneObserverSession.permitsSimulation(target)
            || !acceptsAttack(player, target);
    }

    static boolean acceptsAttack(Entity source, Entity target) {
        if (!(target.getCommandSenderWorld() instanceof ServerLevel level) || !hasZone(level)) return true;
        return ownsPosition(level, target.getRootVehicle().blockPosition())
            && (source == null || ZoneCrossInteraction.action(source, target) || ownsPosition(level, source.getRootVehicle().blockPosition()));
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
            var center = explosion.getPosition();
            BlockBoxGuards.filterExplosion(level, new BlockPos(Mth.floor(center.x), Mth.floor(center.y), Mth.floor(center.z)), blocks);
        }
        if (!hasZone(level)) return;
        var origin = explosion.getPosition();
        boolean owned = ownsPosition(level, new BlockPos(Mth.floor(origin.x), Mth.floor(origin.y), Mth.floor(origin.z)));
        blocks.removeIf(pos -> !owned || !ownsPosition(level, pos));
        entities.removeIf(entity -> !owned || !ownsPosition(level, entity.getRootVehicle().blockPosition())
            || !ZoneObserverSession.permitsSimulation(entity));
    }

    public static boolean canTickEntity(ServerLevel level, Entity carrier) {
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
        return !(world instanceof ServerLevel level) || !hasZone(level) || ownsPosition(level, position);
    }

    static boolean canSpawn(LevelAccessor level, double x, double z) {
        if (SCOPES.isEmpty() || !(level instanceof ServerLevelAccessor accessor)) return true;
        return canTick(accessor.getLevel(), ChunkPos.asLong(SectionPos.blockToSectionCoord(Mth.floor(x)), SectionPos.blockToSectionCoord(Mth.floor(z))));
    }

    static boolean canJoin(Level level, Entity entity) {
        return SCOPES.isEmpty() || !(level instanceof ServerLevel server) || entity instanceof Player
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
