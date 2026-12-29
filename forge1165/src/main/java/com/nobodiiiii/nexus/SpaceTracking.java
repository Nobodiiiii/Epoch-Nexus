package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.dispenser.IPosition;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.network.play.server.SChunkDataPacket;
import net.minecraft.network.play.server.SUnloadChunkPacket;
import net.minecraft.network.play.server.SUpdateLightPacket;
import net.minecraft.util.math.*;
import net.minecraft.util.math.vector.Vector3d;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.server.ChunkHolder;
import net.minecraft.world.server.ServerChunkProvider;

import java.util.*;
import java.util.stream.Stream;

/** Extend only the local player's block/light subscription. Never move the
 * simulation centre or enlarge entity, player or spawn tracking. */
public final class SpaceTracking {
    private SpaceTracking() {}

    static final class Watch {
        final LegacyBox box;
        final ServerPlayerEntity player;
        final BlockBoxManifest manifest;
        final SpaceCellViews views;
        final Map<Long,UUID> columns=new HashMap<>();
        final Map<UUID,AxisAlignedBB> grids=new HashMap<>();
        Watch(LegacyBox box, ServerPlayerEntity player, SpaceCellViews views) {
            this.box=box;
            this.player=player;
            this.views=views;
            manifest=box.manifest();
            manifest.spaces().forEach((key,id)->{
                if (box.owns(key)) columns.put(ChunkPos.asLong(ZoneCells.x(key)>>4,ZoneCells.z(key)>>4),id);
            });
            for (ZoneBounds part:manifest.bounds().terrain().parts()) if (part.plotId()!=null)
                for (com.nobodiiiii.nexus.bridge.ChunkKey key:part.columns())
                    if (box.special() || !manifest.bounds().solidColumnAt(key.x,key.z))
                        columns.put(ChunkPos.asLong(key.x,key.z),part.plotId());
            columns.forEach((key,id)->{
                ChunkPos pos=new ChunkPos(key);
                int x=pos.getMinBlockX(),z=pos.getMinBlockZ();
                grids.merge(id,new AxisAlignedBB(x,0,z,x+16,256,z+16),AxisAlignedBB::minmax);
            });
        }
        UUID space(int x,int z) { return columns.get(ChunkPos.asLong(x>>4,z>>4)); }
        boolean owns(BlockPos pos) {
            return manifest.bounds().ownsBlock(pos.getX(),pos.getY(),pos.getZ())==box.special();
        }
        SpaceCellViews.Pose logical(UUID id) { return id==null ? null : views.logicalPose(manifest.layoutRevision(),id); }
        SpaceCellViews.Pose pose(UUID id) { return id==null ? null : views.pose(manifest.layoutRevision(),id); }
    }

    static volatile Watch active;
    private static final Map<Long,UUID> sent=new HashMap<>();

    private static Watch watch() {
        LegacyWorld local=LegacyHooks.integrated();
        LegacyBox box=local==null ? null : local.box;
        if (box==null || !box.live() || box.archived()) return null;
        SpaceCellViews views=ZoneWorld.spaceViews(box.world);
        if (views==null) return null;
        ServerPlayerEntity player=local.resident();
        if (player==null || player.removed || player.level!=box.world || player.connection==null
                || !player.connection.connection.isMemoryConnection()) return null;
        Watch previous=active;
        BlockBoxManifest manifest=box.manifest();
        if (previous!=null && previous.box==box && previous.player==player && previous.views==views
                && previous.manifest==manifest) return previous;
        if (manifest.spaces().isEmpty() && manifest.bounds().terrain().parts().stream().noneMatch(part->part.plotId()!=null))
            return null;
        Watch watch=new Watch(box,player,views);
        return watch.columns.isEmpty() ? null : watch;
    }

    static void stopped() {
        active=null;
        sent.clear();
    }

    static void tick() {
        Watch previous=active,next=watch();
        if (previous!=next) {
            if (previous!=null) {
                boolean same=next!=null && next.player==previous.player && next.views==previous.views;
                sent.entrySet().removeIf(entry->{
                    if (same && entry.getValue().equals(next.columns.get(entry.getKey()))) return false;
                    if (!previous.player.removed && previous.player.level==previous.box.world) {
                        ChunkPos at=new ChunkPos(entry.getKey());
                        previous.player.connection.send(new SUnloadChunkPacket(at.x,at.z));
                    }
                    return true;
                });
            }
            active=next;
        }
        if (next==null || sent.size()==next.columns.size()) return;
        ServerChunkProvider chunks=next.box.world.getChunkSource();
        next.columns.forEach((key,id)->{
            if (sent.containsKey(key)) return;
            ChunkPos at=new ChunkPos(key);
            Chunk chunk=chunks.getChunkNow(at.x,at.z);
            if (chunk==null) return;
            next.player.connection.send(new SChunkDataPacket(chunk,65535));
            next.player.connection.send(new SUpdateLightPacket(at,chunks.getLightEngine(),true));
            sent.put(key,id);
        });
    }

    public static Stream<ServerPlayerEntity> viewers(Stream<ServerPlayerEntity> original,ChunkHolder holder) {
        Watch watch=active;
        if (watch==null || !sent.containsKey(holder.getPos().toLong())) return original;
        Chunk ticking=holder.getTickingChunk();
        if (ticking==null || ticking.getLevel()!=watch.box.world) return original;
        return Stream.concat(original,Stream.of(watch.player)).distinct();
    }

    public static boolean particleRange(BlockPos eye,IPosition source,double distance,ServerPlayerEntity player) {
        Watch watch=active;
        if (watch!=null && watch.player==player) {
            SpaceCellViews.Pose pose=watch.logical(watch.space(MathHelper.floor(source.x()),MathHelper.floor(source.z())));
            if (pose!=null) {
                com.nobodiiiii.nexus.runtime.SpaceMotion.Vector p=pose.global(source.x(),source.y(),source.z());
                return eye.closerThan(new Vector3d(p.x(),p.y(),p.z()),distance);
            }
        }
        return eye.closerThan(source,distance);
    }
}
