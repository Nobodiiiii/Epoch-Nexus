package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.nobodiiiii.nexus.box.TerrainMemory.*;

/**
 * A conservative upper bound on columns that may already exist in one native
 * Overworld. It only gains bits during the lifetime of its native store. A set
 * bit calls for a real storage check, never a claim about the column's owner.
 */
public final class TerrainOccupancy {
    private static final Pattern REGION_NAME=Pattern.compile("r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca",Pattern.CASE_INSENSITIVE);
    private final Map<Long,long[]> regions=new HashMap<>();
    private boolean disabled;
    record Reservation(int left,int top,int right,int bottom) {
        boolean contains(int x,int z) { return x>=left && x<right && z>=top && z<bottom; }
    }
    private Reservation reserved;
    private TerrainMemory binding;
    private long target;

    private TerrainOccupancy() {}

    public static TerrainOccupancy scan(Path directory) {
        var index=new TerrainOccupancy();
        long start=TerrainMetrics.start();
        try {
            if (Files.notExists(directory,LinkOption.NOFOLLOW_LINKS)) return index;
            var header=ByteBuffer.allocate(4096);
            try (var files=Files.newDirectoryStream(directory)) {
                for (var file:files) {
                    var name=REGION_NAME.matcher(file.getFileName().toString());
                    if (!name.matches()) continue;
                    int x=Integer.parseInt(name.group(1)), z=Integer.parseInt(name.group(2));
                    if ((long)x*32>=ChunkKey.LIMIT || (long)x*32+31 < -ChunkKey.LIMIT
                            || (long)z*32>=ChunkKey.LIMIT || (long)z*32+31 < -ChunkKey.LIMIT) continue;
                    // RegionFile constructors may create, repair or pad the file.
                    // Never open a second writer, even for a malformed header.
                    try (var input=FileChannel.open(file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                        long size=input.size();
                        if (size==0) continue;
                        if (size<8192) throw new IOException("Short region header");
                        header.clear();
                        while (header.hasRemaining()) if (input.read(header)<=0) throw new IOException("Incomplete region header");
                        header.flip();
                        for (int i=0;i<1024;i++) if (header.getInt()!=0)
                            index.add((x<<5)+(i&31),(z<<5)+(i>>5));
                    } catch (IOException unavailable) {
                        // No negative evidence for any column of this region.
                        Arrays.fill(index.region(x,z),-1L);
                    }
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            NexusLog.WARNING.log("地形存储索引不可用，保留逐列原生检查",unavailable);
            index.disable();
        } finally { TerrainMetrics.finish("generationIndex",start); }
        return index;
    }

    private long[] region(int rx,int rz) {
        return regions.computeIfAbsent(((long)rx<<32)|(rz&0xffffffffL),k->new long[16]);
    }
    private boolean add(int x,int z) {
        long[] bits=region(x>>5,z>>5);
        int bit=(x&31)+((z&31)<<5);
        long mask=1L<<(bit&63);
        if ((bits[bit>>6]&mask)!=0) return false;
        bits[bit>>6]|=mask;
        return true;
    }

    /** Called before native storage can accept the write, including unsaved
     * starts. No network, game calls or mount locks on the I/O worker. */
    public synchronized void occupy(int x,int z) {
        if (disabled || x < -ChunkKey.LIMIT || z < -ChunkKey.LIMIT || x>=ChunkKey.LIMIT || z>=ChunkKey.LIMIT
                || !add(x,z) || target==0) return;
        if (binding.apply(target,OCCUPY,x,z,0,null)!=1) disable();
    }

    public synchronized void exclude(int minX,int minZ,int maxX,int maxZ) {
        if (minX>=maxX || minZ>=maxZ) return;
        var next=new Reservation(minX,minZ,maxX,maxZ);
        if (reserved!=null && !reserved.equals(next)) {
            disable();
            return;
        }
        reserved=next;
        if (target!=0 && !publishExclusion()) disable();
    }

    synchronized Reservation reservation() { return reserved; }

    private boolean publishExclusion() {
        return reserved==null || binding.apply(target,EXCLUDE,reserved.left,reserved.top,
            ((long)reserved.right<<32)|(reserved.bottom&0xffffffffL),null)==1;
    }

    public synchronized void disable() {
        if (!disabled) {
            disabled=true;
            if (target!=0) binding.apply(target,DISABLE,0,0,0,null);
            regions.clear();
        }
    }

    synchronized boolean publish(TerrainMemory api,long id) {
        if (disabled) return false;
        binding=api;
        target=id;
        var data=ByteBuffer.allocateDirect(128).order(ByteOrder.LITTLE_ENDIAN);
        for (var entry:regions.entrySet()) {
            long key=entry.getKey();
            data.clear();
            for (long word:entry.getValue()) data.putLong(word);
            data.flip();
            if (api.apply(id,REGION,(int)(key>>32),(int)key,0,data)!=1) return false;
        }
        return publishExclusion();
    }

    synchronized void detach(long id) {
        if (target==id) { target=0; binding=null; }
    }
}
