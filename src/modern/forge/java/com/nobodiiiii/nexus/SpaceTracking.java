package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Position;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;

import java.util.*;

/** Extend the integrated player's native chunk subscription to the material
 * columns. The block entity packets never leave this version's play connection. */
public final class SpaceTracking {
    private SpaceTracking() {}
    record Watch(MinecraftServer server, ServerPlayer player, BlockBoxManifest manifest,
                 boolean special, SpaceCellViews views, Map<Long,UUID> columns,Map<UUID,AABB> grids) {
        UUID space(int x,int z) { return columns.get(ChunkPos.asLong(x>>4,z>>4)); }
        boolean owns(BlockPos pos) {
            return manifest.bounds().ownsBlock(pos.getX(),pos.getY(),pos.getZ())==special;
        }
        SpaceCellViews.Pose logical(UUID id) { return views.logicalPose(manifest.layoutRevision(),id); }
    }
    static volatile Watch active;
    private static final Map<Long,UUID> sent=new HashMap<>();

    static void stopped(ServerStoppedEvent event) {
        active=null;
        sent.clear();
    }

    private static Watch watch(MinecraftServer server) {
        var level=server.overworld();
        var box=BlockBoxWorldStore.session(level);
        if (box==null || box.archived() || box.spatialHost()) return null;
        var manifest=box.manifest();
        var previous=active;
        var link=ZoneWorld.spaceViews(level);
        if (link==null) return null;
        if (previous!=null && previous.server==server && previous.views==link && previous.manifest==manifest
                && ForgeWorldAdapter.level(previous.player)==level && !previous.player.isRemoved()) return previous;
        if (manifest.spaces().isEmpty() && manifest.bounds().terrain().parts().stream().noneMatch(p->p.plotId()!=null))
            return null;
        var columns=new HashMap<Long,UUID>();
        manifest.spaces().forEach((key,id)-> {
            if (box.owns(key)) columns.put(ChunkPos.asLong(ZoneCells.x(key)>>4,ZoneCells.z(key)>>4),id);
        });
        for (var part:manifest.bounds().terrain().parts()) if (part.plotId()!=null)
            for (var c:part.columns()) if (box.special() || !manifest.bounds().solidColumnAt(c.x,c.z))
                columns.put(ChunkPos.asLong(c.x,c.z),part.plotId());
        if (columns.isEmpty()) return null;
        var grids=new HashMap<UUID,AABB>();
        columns.forEach((key,id)->{
            var column=new ChunkPos(key);
            int x=column.getMinBlockX(),z=column.getMinBlockZ();
            grids.merge(id,new AABB(x,level.getMinBuildHeight(),z,x+16,level.getMaxBuildHeight(),z+16),AABB::minmax);
        });
        for (var player:level.players()) if (server.isSingleplayerOwner(player.getGameProfile())
                && ModernPlatform.connection(player).isMemoryConnection())
            return new Watch(server,player,manifest,box.special(),link,Map.copyOf(columns),Map.copyOf(grids));
        return null;
    }

    static void tick(TickEvent.ServerTickEvent event) {
        if (event.phase!=TickEvent.Phase.END) return;
        var server=ForgeBindings.server(event);
        var previous=active;
        var next=watch(server);
        if (previous!=next) {
            if (previous!=null) {
                boolean same=next!=null && next.player==previous.player && next.views==previous.views;
                sent.entrySet().removeIf(entry->{
                    if (same && entry.getValue().equals(next.columns.get(entry.getKey()))) return false;
                    if (!previous.player.isRemoved() && ForgeWorldAdapter.level(previous.player)==server.overworld()) {
                        var at=new ChunkPos(entry.getKey());
                        previous.player.connection.send(new ClientboundForgetLevelChunkPacket(at.x,at.z));
                    }
                    return true;
                });
            }
            active=next;
        }
        if (next==null || sent.size()==next.columns.size()) return;
        var chunks=server.overworld().getChunkSource();
        next.columns.forEach((key,id)->{
            if (sent.containsKey(key)) return;
            var at=new ChunkPos(key);
            var chunk=chunks.getChunkNow(at.x,at.z);
            if (chunk==null) return;
            ForgeWorldAdapter.sendColumn(server.overworld(),chunk,next.player);
            sent.put(key,id);
        });
    }

    // Forge 40 selects all packet recipients in ChunkHolder.broadcast.
    public static List<ServerPlayer> viewers(List<ServerPlayer> original,ChunkHolder holder) {
        return active==null ? original : viewers(original,holder.getTickingChunk());
    }

    /** Only extend the native block/light broadcast, not proximity-dependent
     * simulation, player tracking, spawn eligibility or view distance. */
    public static List<ServerPlayer> viewers(List<ServerPlayer> original,LevelChunk chunk) {
        var watch=active;
        if (watch==null || chunk==null || chunk.getLevel()!=watch.server.overworld()
                || !sent.containsKey(chunk.getPos().toLong()) || original.contains(watch.player)) return original;
        if (original.isEmpty()) return List.of(watch.player);
        var result=new ArrayList<>(original);
        result.add(watch.player);
        return result;
    }

    public static boolean particleRange(BlockPos eye,Position source,double distance,ServerPlayer player) {
        var watch=active;
        if (watch!=null && watch.player==player) {
            var pose=watch.logical(watch.space(net.minecraft.util.Mth.floor(source.x()),net.minecraft.util.Mth.floor(source.z())));
            if (pose!=null) {
                var at=pose.global(source.x(),source.y(),source.z());
                return eye.closerToCenterThan(new Vec3(at.x(),at.y(),at.z()),distance);
            }
        }
        return eye.closerToCenterThan(source,distance);
    }
}
