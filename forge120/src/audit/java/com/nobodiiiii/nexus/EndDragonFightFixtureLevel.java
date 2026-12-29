package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.DragonFightState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.end.EndDragonFight;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Exposes only local authoritative actor and podium lookups to the native fight fixture. */
final class EndDragonFightFixtureLevel extends ServerLevel {
    private static final DimensionType END_DIMENSION=new DimensionType(OptionalLong.of(6000),false,false,false,false,
            1.0D,false,false,0,256,256,BlockTags.INFINIBURN_END,BuiltinDimensionTypes.END_EFFECTS,0.0F,
            new DimensionType.MonsterSettings(false,true,UniformInt.of(0,7),0));
    long seed;
    Map<UUID,Entity> entities;
    BlockPos podium;
    boolean loaded;
    int blockWrites;
    int projectileShots;
    int projectileLandings;
    int pearlDeathPackets, pearlDeathParticles, pearlDeathEvents;
    int impactEvents;
    int snowballBursts;
    int explosions;
    float explosionRadius;
    boolean explosionFire;
    boolean failExplosion;
    GameRules gameRules;
    Predicate<Entity> allowNativeSpawn;
    Runnable afterAcceptedSpawn;
    Runnable afterPlayerMove;
    Map<BlockPos, BlockState> projectileBlocks;
    com.nobodiiiii.nexus.box.BlockBoxWorldStore.Session boxSession;
    BiPredicate<Integer, Integer> projectileChunkLoaded;
    PearlChunks pearlChunks;
    MinecraftServer pearlFixtureServer;
    LevelTicks<Block> boundaryTicks;
    net.minecraft.world.level.block.entity.BlockEntity boundaryContainer;
    int containerSignalUpdates;
    BlockPos boundaryWrite;
    WorldBorder placementBorder;
    BlockPos protectedBlock;
    java.util.function.BiPredicate<BlockPos,BlockState> placementGate;
    Map<BlockPos, Integer> miningCracks;
    int scheduledBoundaryDelay;

    private EndDragonFightFixtureLevel() { super(null,null,null,null,null,null,null,false,0L,List.of(),false,null); }

    static EndDragonFightFixtureLevel create(long seed) throws ReflectiveOperationException {
        EndDragonFightFixtureLevel level=NativeProjectileTest.allocate(EndDragonFightFixtureLevel.class);
        var updater = Level.class.getDeclaredField("neighborUpdater");
        updater.setAccessible(true);
        updater.set(level, new net.minecraft.world.level.redstone.CollectingNeighborUpdater(level, 512));
        level.seed=seed;
        level.entities=new HashMap<>();
        level.projectileBlocks=new HashMap<>();
        level.loaded=true;
        level.gameRules=new GameRules();
        return level;
    }

    void mount(EndDragonFight fight) { setDragonFight(fight); }

    EndDragonFight nativeFight(DragonFightState state) {
        EndDragonFight.Data data=state==null?EndDragonFight.Data.DEFAULT:new EndDragonFight.Data(
                state.needsStateScanning,state.dragonKilled,state.previouslyKilled,false,
                Optional.ofNullable(state.dragonId).map(UUID::fromString),
                Optional.ofNullable(state.exitPortal).map(pos->new BlockPos(pos[0],pos[1],pos[2])),
                Optional.ofNullable(state.gateways).map(values->Arrays.stream(values).boxed().toList()));
        return new EndDragonFight(this,seed,data);
    }

    @Override public ResourceKey<Level> dimension() { return Level.END; }
    @Override public MinecraftServer getServer() { return pearlFixtureServer == null ? super.getServer() : pearlFixtureServer; }
    @Override public net.minecraft.server.ServerScoreboard getScoreboard() {
        return pearlFixtureServer == null ? super.getScoreboard() : pearlFixtureServer.getScoreboard();
    }
    @Override public BlockPos getSharedSpawnPos() { return new BlockPos(0,65,0); }
    @Override public float getSharedSpawnAngle() { return 0; }
    @Override public long getGameTime() { return 100L; }
    @Override public boolean noCollision(Entity entity) { return true; }
    @Override public WorldBorder getWorldBorder() {
        return placementBorder == null ? super.getWorldBorder() : placementBorder;
    }
    @Override public boolean mayInteract(Player player, BlockPos pos) {
        return placementBorder == null ? super.mayInteract(player, pos) : !pos.equals(protectedBlock);
    }
    @Override public void destroyBlockProgress(int playerId, BlockPos pos, int stage) {
        if (miningCracks == null) super.destroyBlockProgress(playerId, pos, stage);
        else miningCracks.put(pos, stage);
    }
    @Override public ServerChunkCache getChunkSource() { return pearlChunks == null ? super.getChunkSource() : pearlChunks; }
    void setPearlChunks(boolean listener) throws ReflectiveOperationException {
        pearlChunks = NativeProjectileTest.allocate(PearlChunks.class);
        pearlChunks.chunks = PearlListenerFixture.chunks(listener);
    }
    void setPearlDestinationListener() throws ReflectiveOperationException {
        pearlChunks.chunks = PearlListenerFixture.chunks(2);
    }
    private static final class PearlChunks extends ServerChunkCache {
        Map<Long, LevelChunk> chunks;
        boolean riding;
        private PearlChunks() throws java.io.IOException { super(null,null,null,null,null,null,0,0,false,null,null,null); }
        @Override public LevelChunk getChunkNow(int x, int z) { return chunks.get(ChunkPos.asLong(x,z)); }
        @Override public <T> void addRegionTicket(net.minecraft.server.level.TicketType<T> type, ChunkPos pos, int distance, T key) { }
        @Override public <T> void removeRegionTicket(net.minecraft.server.level.TicketType<T> type, ChunkPos pos, int distance, T key) { }
        @Override public void broadcast(Entity entity, net.minecraft.network.protocol.Packet<?> packet) {
            if (!riding) super.broadcast(entity, packet);
        }
    }
    void initializeRidingFixture() throws ReflectiveOperationException {
        setPearlChunks(false);
        pearlChunks.riding = true;
        var managerType = net.minecraft.world.level.entity.PersistentEntitySectionManager.class;
        var manager = NativeProjectileTest.allocate(managerType);
        var known = managerType.getDeclaredField("knownUuids");
        known.setAccessible(true);
        known.set(manager, entities.keySet());
        var field = ServerLevel.class.getDeclaredField("entityManager");
        field.setAccessible(true);
        field.set(this, manager);
        var players = ServerLevel.class.getDeclaredField("players");
        players.setAccessible(true);
        players.set(this, List.of());
    }
    @Override public boolean noCollision(Entity entity, AABB box) {
        return pearlChunks != null && pearlChunks.riding || super.noCollision(entity, box);
    }
    @Override public Iterable<Entity> getAllEntities() {
        return pearlChunks != null && pearlChunks.riding ? entities.values() : super.getAllEntities();
    }
    @Override public DimensionType dimensionType() { return END_DIMENSION; }
    @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
        return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
    }
    @Override public long getSeed() { return seed; }
    @Override public Entity getEntity(UUID id) { return entities.get(id); }
    @Override public boolean addFreshEntity(Entity entity) {
        if (allowNativeSpawn != null && !allowNativeSpawn.test(entity)) return false;
        boolean accepted = entities.putIfAbsent(entity.getUUID(),entity)==null;
        if (accepted && afterAcceptedSpawn != null) {
            Runnable callback = afterAcceptedSpawn;
            afterAcceptedSpawn = null;
            callback.run();
        }
        return accepted;
    }
    @Override public List<Entity> getEntities(Entity excluded,AABB bounds,Predicate<? super Entity> filter) {
        return entities.values().stream().filter(entity -> entity!=excluded && !entity.isRemoved()
                && entity.getBoundingBox().intersects(bounds) && filter.test(entity)).toList();
    }
    @Override public <T extends Entity> List<T> getEntitiesOfClass(Class<T> type,AABB bounds) {
        return getEntities((Entity)null,bounds,type::isInstance).stream().map(type::cast).toList();
    }
    @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity,T> type,AABB bounds,Predicate<? super T> filter) {
        return getEntities((Entity)null,bounds,entity -> true).stream().map(type::tryCast)
                .filter(entity -> entity != null && filter.test(entity)).toList();
    }
    @Override public boolean hasChunk(int x,int z) { return loaded && (projectileChunkLoaded == null || projectileChunkLoaded.test(x,z)); }
    @Override public boolean isRainingAt(BlockPos pos) { return false; }
    @Override public int getMinBuildHeight() { return 0; }
    @Override public int getHeight() { return 256; }
    @Override public GameRules getGameRules() { return gameRules; }
    @Override public ProfilerFiller getProfiler() { return InactiveProfiler.INSTANCE; }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public void levelEvent(Player player,int id,BlockPos pos,int data) { if (id==2006) impactEvents++; }
    @Override public void broadcastEntityEvent(Entity entity,byte event) {
        if (event==3) snowballBursts++;
        if (event==60) pearlDeathParticles++;
    }
    @Override public void playSound(Player player, double x, double y, double z, net.minecraft.sounds.SoundEvent sound,
                                    net.minecraft.sounds.SoundSource category, float volume, float pitch) { }
    @Override public void broadcastDamageEvent(Entity entity, net.minecraft.world.damagesource.DamageSource damage) { }
    @Override public Explosion explode(Entity source,double x,double y,double z,float radius,boolean fire,Level.ExplosionInteraction interaction) {
        if (failExplosion) throw new IllegalStateException("fixture interrupted the stock explosion");
        explosions++;
        explosionRadius=radius;
        explosionFire=fire;
        return null;
    }
    @Override public void gameEvent(GameEvent event,Vec3 pos,GameEvent.Context context) {
        if (event==GameEvent.PROJECTILE_SHOOT) projectileShots++;
        if (event==GameEvent.PROJECTILE_LAND) projectileLandings++;
        if (event==GameEvent.ENTITY_DIE) pearlDeathEvents++;
    }
    @Override public BlockState getBlockState(BlockPos pos) {
        // This fixture overrides Level and therefore bypasses its coremod entry.
        if (boxSession != null) {
            var virtual = boxSession.proxySync().view(pos);
            if (virtual != null) return virtual;
        }
        BlockState projectile = projectileBlocks.get(pos);
        if (projectile != null) return projectile;
        boolean column=podium!=null && pos.getX()==podium.getX() && pos.getZ()==podium.getZ()
                && pos.getY()>=podium.getY() && pos.getY()<podium.getY()+4;
        return (column?Blocks.BEDROCK:Blocks.AIR).defaultBlockState();
    }
    @Override public void removeBlockEntity(BlockPos pos) {
        if (boundaryContainer != null && boundaryContainer.getBlockPos().equals(pos)) {
            boundaryContainer.setRemoved();
            boundaryContainer = null;
        } else super.removeBlockEntity(pos);
    }
    @Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
        if (boundaryContainer != null && boundaryContainer.getBlockPos().equals(pos)) return boundaryContainer;
        return boundaryTicks == null ? super.getBlockEntity(pos) : null;
    }
    @Override public void updateNeighbourForOutputSignal(BlockPos pos, Block block) {
        if (boundaryContainer != null && boundaryContainer.getBlockPos().equals(pos)) containerSignalUpdates++;
        else super.updateNeighbourForOutputSignal(pos, block);
    }
    @Override public void blockEntityChanged(BlockPos pos) {
        if (boundaryContainer == null || !boundaryContainer.getBlockPos().equals(pos)) super.blockEntityChanged(pos);
    }
    void recordBoundary(BlockPos target) {
        boundaryTicks = new LevelTicks<>(ignored -> true, () -> InactiveProfiler.INSTANCE);
        boundaryTicks.addContainer(new ChunkPos(target), new LevelChunkTicks<>());
    }
    @Override public LevelTicks<Block> getBlockTicks() {
        return boundaryTicks == null ? super.getBlockTicks() : boundaryTicks;
    }
    @Override public void scheduleTick(BlockPos target, Block block, int delay) {
        scheduleTick(target, block, delay, TickPriority.NORMAL);
    }
    @Override public void scheduleTick(BlockPos target, Block block, int delay, TickPriority priority) {
        if (boundaryTicks == null) { super.scheduleTick(target, block, delay, priority); return; }
        scheduledBoundaryDelay = delay;
        boundaryTicks.schedule(new ScheduledTick<>(block, target, delay, priority, 0));
    }
    @Override public void neighborChanged(BlockPos target, Block block, BlockPos origin) {
        if (boundaryTicks == null) { super.neighborChanged(target, block, origin); return; }
        getBlockState(target).neighborChanged(this, target, block, origin, false);
    }
    @Override public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
        if (placementGate == null) super.sendBlockUpdated(pos, oldState, newState, flags);
    }
    @Override public void markAndNotifyBlock(BlockPos pos, net.minecraft.world.level.chunk.LevelChunk chunk,
                                              BlockState oldState, BlockState newState, int flags, int depth) {
        if (placementGate == null) super.markAndNotifyBlock(pos, chunk, oldState, newState, flags, depth);
    }
    @Override public void updateNeighborsAt(BlockPos pos, Block block) {
        if (placementGate == null) super.updateNeighborsAt(pos, block);
    }
    @Override public LevelChunk getChunkAt(BlockPos pos) {
        return placementGate == null ? super.getChunkAt(pos) : pearlChunks.getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
    }
    @Override public boolean setBlock(BlockPos pos,BlockState state,int flags) {
        if (placementGate != null && captureBlockSnapshots && !restoringBlockSnapshots) {
            capturedBlockSnapshots.add(net.minecraftforge.common.util.BlockSnapshot.create(dimension(), this, pos, flags));
            if (!placementGate.test(pos,state)) {
                capturedBlockSnapshots.remove(capturedBlockSnapshots.size() - 1);
                return false;
            }
        }
        blockWrites++;
        if (boundaryTicks != null) {
            boundaryWrite = pos.immutable();
            projectileBlocks.put(boundaryWrite, state);
        }
        return true;
    }
}
