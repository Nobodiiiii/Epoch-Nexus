package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

/** Read the spatial host's bindings. The material owner never publishes its own plot index. */
public final class SpaceColumns extends AbstractMap<ChunkKey,UUID> {
    public static final SpaceColumns EMPTY = new SpaceColumns(Map.of());
    private final Map<ChunkKey,UUID> bindings;
    private final long[] keys;
    private final UUID[] values;
    private final int minX, maxX, minZ, maxZ;

    // Publish the iteration view and point index together. A null value marks
    // an empty slot, so the origin and negative coordinates need no sentinel.
    private SpaceColumns(Map<ChunkKey,UUID> columns) {
        bindings=Map.copyOf(columns);
        keys=new long[Integer.highestOneBit(bindings.size())*4];
        values=new UUID[keys.length];
        int left=ChunkKey.LIMIT, right=-ChunkKey.LIMIT, north=ChunkKey.LIMIT, south=-ChunkKey.LIMIT;
        for (var entry:bindings.entrySet()) {
            var c=entry.getKey();
            left=Math.min(left,c.x);
            right=Math.max(right,c.x);
            north=Math.min(north,c.z);
            south=Math.max(south,c.z);
            int slot=slot(c.x,c.z);
            keys[slot]=key(c.x,c.z);
            values[slot]=entry.getValue();
        }
        minX=left;
        maxX=right;
        minZ=north;
        maxZ=south;
    }

    private static long key(int x,int z) { return ((long)x<<32) | (z & 0xffffffffL); }

    private int slot(int x,int z) {
        int hash=x*0x9e3779b9 + z;
        int i=(hash ^ (hash >>> 16)) & (keys.length-1);
        while (values[i]!=null && keys[i]!=key(x,z)) i=(i+1)&(keys.length-1);
        return i;
    }

    public UUID column(int cx,int cz) {
        if (cx<minX || cx>maxX || cz<minZ || cz>maxZ) return null;
        return values[slot(cx,cz)];
    }

    @Override public Set<Entry<ChunkKey,UUID>> entrySet() { return bindings.entrySet(); }
    @Override public UUID get(Object key) {
        return key instanceof ChunkKey c ? column(c.x,c.z) : null;
    }

    public static Map<ChunkKey,UUID> read(BlockBoxManifest manifest,Path root) throws IOException {
        var file=manifest.directory(root).resolve("plots.json");
        var live=LiveMount.find(root,manifest.zoneId());
        if (live==null && !Files.exists(file)) return Map.of();
        if (live==null && !AtomicFiles.inside(file,root)) throw new IOException("子世界索引路径无效");
        var result=new LinkedHashMap<ChunkKey,UUID>();
        for (var entry:(live==null ? AtomicFiles.readObject(file) : live.plots()).entrySet())
            result.put(ChunkKey.parse(entry.getKey()),UUID.fromString(entry.getValue().getAsString()));
        return result;
    }

    public static UUID at(Map<ChunkKey,UUID> columns,int x,int z) {
        if (columns instanceof SpaceColumns index) return index.column(x>>4,z>>4);
        if (columns.isEmpty() || x < -30000000 || x >= 30000000 || z < -30000000 || z >= 30000000) return null;
        return columns.get(new ChunkKey(x>>4,z>>4));
    }

    /** The control receiver can check reservations off-thread. Publish only the
     * immutable manifest and the columns confirmed for this layout, never a live level. */
    private record Ports(BlockBoxManifest manifest,Map<ChunkKey,UUID> columns,boolean guestHostsSpace)
            implements ResourceScope {
        @Override public UUID zoneId() { return manifest.zoneId(); }
        @Override public com.nobodiiiii.nexus.zone.ZoneBounds bounds() { return manifest.bounds(); }
        @Override public String mainInstanceId() { return manifest.mainInstanceId(); }
        @Override public String targetInstanceId() { return manifest.targetInstanceId(); }
        @Override public long geometryRevision() { return manifest.geometryRevision(); }
        @Override public long scopeEpoch() { return manifest.scopeEpoch(); }
        @Override public long layoutRevision() { return manifest.layoutRevision(); }
        @Override public UUID portSpace(long pos) {
            var id=at(columns,ZoneCells.x(pos),ZoneCells.z(pos));
            return id!=null ? id : ResourceScope.super.portSpace(pos);
        }
        @Override public boolean ownsPort(long pos,boolean guest) {
            return manifest.ownsCell(pos,guest,guest==guestHostsSpace,portSpace(pos));
        }
    }

    static ResourceScope ports(BlockBoxManifest manifest,Map<ChunkKey,UUID> columns,boolean guestHostsSpace) {
        return columns.isEmpty() ? manifest : new Ports(manifest,columns,guestHostsSpace);
    }

    /** A neighbouring column is part of a grid only after confirmation from its host. */
    public static SpaceColumns cells(BlockBoxManifest manifest,Function<ChunkKey,UUID> lookup) {
        if (manifest.spaces().isEmpty()) return EMPTY;
        var result=new HashMap<ChunkKey,UUID>();
        manifest.spaces().forEach((key,id)->{
            int x=ZoneCells.x(key),z=ZoneCells.z(key);
            var column=new ChunkKey(x>>4,z>>4);
            var prior=result.putIfAbsent(column,id);
            if (prior!=null && !prior.equals(id)) throw new IllegalStateException("同一存储列绑定了不同的移动空间");
            for (int side=0;side<4;side++) {
                int cx=(x+(side==0 ? -1 : side==1 ? 1 : 0))>>4;
                int cz=(z+(side==2 ? -1 : side==3 ? 1 : 0))>>4;
                if (cx==column.x && cz==column.z || cx < -ChunkKey.LIMIT || cx>=ChunkKey.LIMIT
                        || cz < -ChunkKey.LIMIT || cz>=ChunkKey.LIMIT) continue;
                var near=new ChunkKey(cx,cz);
                if (!result.containsKey(near) && id.equals(lookup.apply(near))) result.put(near,id);
            }
        });
        return new SpaceColumns(result);
    }
}
