package com.nobodiiiii.nexus;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Native operations shared by the two resident modern adapters at a fenced tick boundary. */
final class ZoneColumnTransition {
    record Basis(ChunkKey column, long revision) {}

    static JsonObject registration(WorldService service, String scope, ChunkKey column, long epoch, String state) throws IOException {
        JsonObject catalog = service.callZone("zoneStatus", new JsonObject(), UUID.randomUUID()).getAsJsonObject();
        for (JsonElement value : catalog.getAsJsonArray("zones")) {
            JsonObject zone = value.getAsJsonObject();
            if (!scope.equals("zone:" + zone.get("zoneId").getAsString())) continue;
            if ((epoch < 0 || epoch == zone.get("scopeEpoch").getAsLong()) && (state == null || state.equals(zone.get("state").getAsString()))
                    && (column == null || ZoneBounds.registered(zone, -64, 320).columns().contains(column)))
                return zone;
            break;
        }
        throw new IOException("时区登记的区块、状态或写权代次已变化");
    }

    static void preflight(ServerLevel level, ChunkKey column) throws IOException {
        if (!level.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(column.x, column.z)))
            throw new IOException("时区目标列的实体页尚未进入原生模拟");
        int x0 = column.x * 16, z0 = column.z * 16;
        BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos();
        for (int y = level.getMinBuildHeight(); y < level.getMaxBuildHeight(); y++) {
            for (int offset = 0; offset < 16; offset++) {
                checkFace(level, position.set(x0, y, z0 + offset), Direction.WEST);
                checkFace(level, position.set(x0 + 15, y, z0 + offset), Direction.EAST);
                checkFace(level, position.set(x0 + offset, y, z0), Direction.NORTH);
                checkFace(level, position.set(x0 + offset, y, z0 + 15), Direction.SOUTH);
            }
        }
        for (Entity entity : level.getAllEntities()) {
            if (entity.isPassenger() || entity.isRemoved()) continue;
            boolean inside = owns(column, entity);
            if (entity.getSelfAndPassengers().anyMatch(node -> inside != owns(column, node)))
                throw new IOException("载具和乘客分处时区边界两侧 " + entity.getUUID());
            if (inside) entity.getSelfAndPassengers().forEach(ModernTerrain::mark);
        }
    }

    static JsonObject safeMainPosition(ServerLevel level, ServerPlayer player, ChunkKey column) throws IOException {
        return safeMainPosition(level, player, new ZoneBounds(List.of(column), level.getMinBuildHeight(), level.getMaxBuildHeight()));
    }

    static JsonObject safeMainPosition(ServerLevel level, ServerPlayer player, ZoneBounds bounds) throws IOException {
        if (bounds.isBlockBox()) return safeBoxPosition(level, player, bounds, null);
        if (!bounds.owns(player.getX(), player.getZ())) return position(level, player.getX(), player.getY(), player.getZ());
        JsonObject safest = null;
        double distance = Double.POSITIVE_INFINITY;
        int preferredY = (int) Math.floor(player.getY());
        for (ChunkKey column : bounds.columns()) for (Direction side : Direction.Plane.HORIZONTAL) {
            if (bounds.ownsColumn(column.x + side.getStepX(), column.z + side.getStepZ())) continue;
            int minX = column.x * 16, minZ = column.z * 16;
            for (int offset = 0; offset < 16; offset++) {
                int x = side == Direction.WEST ? minX - 1 : side == Direction.EAST ? minX + 16 : minX + offset;
                int z = side == Direction.NORTH ? minZ - 1 : side == Direction.SOUTH ? minZ + 16 : minZ + offset;
                if (!level.hasChunkAt(new BlockPos(x, preferredY, z))) continue;
                int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                for (int y : new int[]{preferredY, surface}) {
                    if (y <= level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) continue;
                    double distanceToPlayer = player.distanceToSqr(x + 0.5, y, z + 0.5);
                    if (distanceToPlayer >= distance) continue;
                    var base = new BlockPos(x, y - 1, z);
                    if (!safeSupport(level, player, base)) continue;
                    var box = player.getDimensions(net.minecraft.world.entity.Pose.STANDING).makeBoundingBox(x + 0.5, y, z + 0.5);
                    if (!level.getWorldBorder().isWithinBounds(box) || !level.noCollision(player, box) || level.containsAnyLiquid(box)) continue;
                    safest = position(level, x + 0.5, y, z + 0.5);
                    distance = distanceToPlayer;
                }
            }
        }
        if (safest == null) throw new IOException("时区四侧已加载邻列中没有可用的主区撤离落脚点");
        return safest;
    }

    static JsonObject safeBoxPosition(ServerLevel level, ServerPlayer player, ZoneBounds bounds, JsonObject saved) throws IOException {
        if (saved != null && level.dimension().location().toString().equals(saved.get("dimension").getAsString())) {
            var at = com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point.read(saved);
            if (safeBoxLanding(level, player, bounds, at.x, at.y, at.z)) return saved;
        }
        if (safeBoxLanding(level, player, bounds, player.getX(), player.getY(), player.getZ()))
            return position(level, player.getX(), player.getY(), player.getZ());

        var nearby = bounds.partAt(player.getX(), player.getY(), player.getZ());
        if (nearby == null) nearby = bounds;
        int x0 = Math.max(nearby.minX, Math.min(nearby.maxX - 1, (int) Math.floor(player.getX())));
        int y0 = (int) Math.floor(player.getY());
        int z0 = Math.max(nearby.minZ, Math.min(nearby.maxZ - 1, (int) Math.floor(player.getZ())));
        JsonObject best = null;
        double distance = Double.POSITIVE_INFINITY;
        var columns = new java.util.LinkedHashSet<BlockColumn>();
        for (int offset = -5; offset <= 5; offset++) {
            for (int side : new int[]{nearby.minX - 1, nearby.maxX}) addBlockColumn(columns, side, z0 + offset);
            for (int side : new int[]{nearby.minZ - 1, nearby.maxZ}) addBlockColumn(columns, x0 + offset, side);
            for (int side : new int[]{bounds.minX - 1, bounds.maxX}) addBlockColumn(columns, side, z0 + offset);
            for (int side : new int[]{bounds.minZ - 1, bounds.maxZ}) addBlockColumn(columns, x0 + offset, side);
            for (int dz = -5; dz <= 5; dz++) addBlockColumn(columns, x0 + offset, z0 + dz);
        }
        for (var column : columns) {
            int x = column.x, z = column.z;
            if (!level.hasChunkAt(new BlockPos(x, y0, z))) continue;
            double cx = x + .5, cz = z + .5;
            int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            for (int center : new int[]{y0, nearby.maxY + 1, nearby.minY - 2, surface})
                for (int y = center - 4; y <= center + 4; y++) {
                    double next = player.distanceToSqr(cx, y, cz);
                    if (next >= distance || !safeBoxLanding(level, player, bounds, cx, y, cz)) continue;
                    best = position(level, cx, y, cz);
                    distance = next;
                }
        }
        if (best == null) {
            var spawn = level.getSharedSpawnPos();
            for (int dz = -3; dz <= 3; dz++) for (int dx = -3; dx <= 3; dx++) {
                var at = spawn.offset(dx, 0, dz);
                if (!level.hasChunkAt(at)) continue;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, at.getX(), at.getZ());
                if (safeBoxLanding(level, player, bounds, at.getX() + .5, y, at.getZ() + .5))
                    return position(level, at.getX() + .5, y, at.getZ() + .5);
            }
            throw new IOException("方块盒六面附近没有已经加载的安全主世界落脚点");
        }
        return best;
    }

    private record BlockColumn(int x, int z) {}

    private static void addBlockColumn(java.util.Set<BlockColumn> columns, int x, int z) {
        if (Math.abs((long) x) < ChunkKey.LIMIT * 16L && Math.abs((long) z) < ChunkKey.LIMIT * 16L)
            columns.add(new BlockColumn(x, z));
    }

    static boolean safeBoxLanding(ServerLevel level, ServerPlayer player, ZoneBounds bounds, double x, double y, double z) {
        if (y < level.getMinBuildHeight() + 1 || y >= level.getMaxBuildHeight() - 1) return false;
        if (Math.abs(y - Math.rint(y)) > .08) return false;
        var box = player.getDimensions(net.minecraft.world.entity.Pose.STANDING).makeBoundingBox(x, y, z);
        if (!com.nobodiiiii.nexus.zone.ZoneInteractionRules.clearOfBox(bounds, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)) return false;
        var feet = new BlockPos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        var base = feet.below();
        if (bounds.ownsBlock(base.getX(), base.getY(), base.getZ()) || !level.hasChunkAt(base)) return false;
        return safeSupport(level, player, base) && level.getWorldBorder().isWithinBounds(box)
            && level.noCollision(player, box) && !level.containsAnyLiquid(box);
    }

    private static boolean safeSupport(ServerLevel level, ServerPlayer player, BlockPos base) {
        var floor = level.getBlockState(base);
        var type = player.getType();
        if (!floor.isFaceSturdy(level, base, Direction.UP) || type.isBlockDangerous(floor)) return false;
        var feet = level.getBlockState(base.above());
        var head = level.getBlockState(base.above(2));
        return !type.isBlockDangerous(feet) && !type.isBlockDangerous(head)
            && !feet.is(ForgeWorldAdapter.INVALID_SPAWN) && !head.is(ForgeWorldAdapter.INVALID_SPAWN);
    }

    private static JsonObject position(ServerLevel level, double x, double y, double z) {
        JsonObject position = new JsonObject();
        position.addProperty("dimension", level.dimension().location().toString());
        position.addProperty("x", x);
        position.addProperty("y", y);
        position.addProperty("z", z);
        return position;
    }

    private static boolean owns(ChunkKey column, Entity entity) {
        var pos = entity.chunkPosition();
        return column.x == pos.x && column.z == pos.z;
    }

    private static void checkFace(ServerLevel level, BlockPos position, Direction outward) throws IOException {
        if (connects(level.getBlockState(position), outward)
                || connects(level.getBlockState(position.relative(outward)), outward.getOpposite()))
            throw new IOException("方块结构横跨时区边界 " + position.toShortString());
    }

    static boolean connects(BlockState state, Direction face) {
        if (state.getBlock() instanceof ChestBlock)
            return state.getValue(ChestBlock.TYPE) != ChestType.SINGLE && ChestBlock.getConnectedDirection(state) == face;
        if (state.getBlock() instanceof BedBlock)
            return (state.getValue(BedBlock.PART) == BedPart.FOOT ? state.getValue(BedBlock.FACING)
                : state.getValue(BedBlock.FACING).getOpposite()) == face;
        if (state.getBlock() instanceof PistonBaseBlock)
            return state.getValue(PistonBaseBlock.EXTENDED) && state.getValue(PistonBaseBlock.FACING) == face;
        if (state.getBlock() instanceof PistonHeadBlock)
            return state.getValue(PistonHeadBlock.FACING).getOpposite() == face;
        return state.getBlock() instanceof MovingPistonBlock;
    }

    static void discardActors(ServerLevel level, ChunkKey column) throws IOException {
        List<Entity> roots = new ArrayList<>();
        for (Entity entity : level.getAllEntities())
            if (!entity.isRemoved() && !entity.isPassenger() && !(entity instanceof Player) && owns(column, entity)) roots.add(entity);
        for (Entity root : roots) {
            for (Entity player : root.getSelfAndPassengers().filter(Player.class::isInstance).toList()) {
                var position = player.position();
                player.stopRiding();
                if (player.isPassenger()) throw new IOException("原生玩家仍在待迁出的载具上");
                if (player instanceof ServerPlayer nativePlayer)
                    nativePlayer.connection.teleport(position.x, position.y, position.z, player.getYRot(), player.getXRot());
            }
        }
        for (Entity root : roots)
            if (!ModernTerrain.retained(root))
                root.getSelfAndPassengers().filter(entity -> !(entity instanceof Player)).toList().forEach(Entity::discard);
    }

    static void relight(ServerLevel level, LevelChunk column) throws Exception {
        var cache = level.getChunkSource();
        var engine = cache.getLightEngine();
        var light = engine.lightChunk(column, false);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!light.isDone()) {
            engine.tryScheduleUpdate();
            cache.pollTask();
            if (System.nanoTime() >= deadline) throw new IOException("时区列光照更新超时");
            Thread.sleep(1);
        }
        light.join();
    }

    private ZoneColumnTransition() {}
}
