package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.box.TerrainOccupancy;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.IChunkLoader;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** One integrated overworld. Only its provider selects the directory. Other loaders
 * may write the same storage, but cannot replace the provider or its index. */
final class LegacyTerrainIndex {
    private static final Map<Path,LegacyTerrainIndex> opening=new HashMap<>();
    private static final Map<Path,Path> directories=new HashMap<>();
    private static boolean uncertain;
    private static LegacyTerrainIndex current;
    private final Path root;
    private WorldServer world;
    private AnvilChunkLoader loader;
    private TerrainOccupancy index;
    private Map<Long,BitSet> journal=new HashMap<>();

    private LegacyTerrainIndex(Path root) { this.root=root; }

    // Resolve aliases once on loader construction, never while writing a region.
    static void register(File directory) {
        if (LegacyRuntime.current==null) return;
        try {
            Path requested=directory.toPath().toAbsolutePath().normalize();
            Path real=directory.toPath().toRealPath();
            synchronized (LegacyTerrainIndex.class) {
                if (!requested.equals(real) && opening.containsKey(requested)) disable();
                Path previous=directories.put(requested,real);
                if (previous!=null && !previous.equals(real)) disable();
                directories.put(real,real);
            }
        } catch (IOException | SecurityException failed) {
            synchronized (LegacyTerrainIndex.class) { disable(); }
        }
    }

    private static void disable() {
        uncertain=true;
        if (current!=null && current.index!=null) current.index.disable();
    }

    // This callback runs before WorldServer.chunkProvider has been assigned.
    static void open(IChunkLoader loader,WorldServer world) {
        if (LegacyRuntime.current==null || LegacyBindings.dimension(world)!=0
                || !LegacyAnvil.integrated(world)) return;
        synchronized (LegacyTerrainIndex.class) {
            if (current!=null && current.index!=null) current.index.disable();
            current=null;
            if (loader instanceof AnvilChunkLoader) {
                AnvilChunkLoader anvil=(AnvilChunkLoader)loader;
                current=directory(anvil.chunkSaveLocation.toPath());
                current.world=world;
                current.loader=anvil;
            }
            opening.clear();
        }
    }

    static synchronized void close(World world) {
        if (current==null || current.world!=world) return;
        if (current.index!=null) current.index.disable();
        current=null;
        directories.clear();
        uncertain=false;
    }

    private static LegacyTerrainIndex directory(Path path) {
        Path requested=path.toAbsolutePath().normalize();
        Path root=directories.get(requested);
        if (root==null) {
            if (current!=null) disable();
            root=requested;
        }
        if (current!=null) return root.equals(current.root) ? current : null;
        return opening.computeIfAbsent(root,LegacyTerrainIndex::new);
    }

    static synchronized void occupied(World world,int x,int z) {
        if (current!=null && current.world==world) current.mark(x,z);
    }

    // Mark before enqueue, including when a loader replaces its own queue implementation.
    static synchronized void queued(AnvilChunkLoader loader,int x,int z) {
        if (LegacyRuntime.current==null) return;
        LegacyTerrainIndex owner=current!=null && current.loader==loader ? current : directory(loader.chunkSaveLocation.toPath());
        if (owner!=null) owner.mark(x,z);
    }

    // Direct region streams can bypass AnvilChunkLoader. RegionFile.write also
    // reaches here under its monitor. No file I/O, world queries or RPCs here.
    static synchronized void output(File file,int x,int z) {
        if (LegacyRuntime.current==null || (x|z)<0 || x>=32 || z>=32) return;
        File region=file.getParentFile();
        if (region==null || !"region".equalsIgnoreCase(region.getName())) return;
        String name=file.getName();
        int split=name.indexOf('.',2);
        if (split<3 || !name.regionMatches(true,0,"r.",0,2)
                || !name.regionMatches(true,name.length()-4,".mca",0,4) || split>=name.length()-5) return;
        long cx,cz;
        try {
            cx=32L*Integer.parseInt(name.substring(2,split))+x;
            cz=32L*Integer.parseInt(name.substring(split+1,name.length()-4))+z;
        } catch (NumberFormatException unrelated) { return; }
        if (cx < -ChunkKey.LIMIT || cx>=ChunkKey.LIMIT || cz < -ChunkKey.LIMIT || cz>=ChunkKey.LIMIT) return;
        LegacyTerrainIndex owner=directory(region.toPath().toAbsolutePath().getParent());
        if (owner!=null) owner.mark((int)cx,(int)cz);
    }

    private void mark(int x,int z) {
        if (x < -ChunkKey.LIMIT || x>=ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z>=ChunkKey.LIMIT) return;
        if (index!=null) index.occupy(x,z);
        else journal.computeIfAbsent(LegacyCarriers.key(x>>5,z>>5),key->new BitSet(1024)).set((x&31)+((z&31)<<5));
    }

    static void bind(WorldServer world,LiveMount memory) {
        LegacyTerrainIndex owner;
        synchronized (LegacyTerrainIndex.class) { owner=current; }
        if (owner==null || owner.world!=world || owner.loader!=LegacyAnvil.loader(world)) {
            LegacyRuntime.current.error("terrainIndexError",new IllegalStateException("未确认旧版原生地形存储初始化"));
            return;
        }
        if (owner.index==null) {
            try {
                Class.forName("net.minecraft.world.chunk.storage.RegionFile",false,LegacyNative.class.getClassLoader());
                for (String hook:new String[]{"terrainDirectory","terrainStorage","terrainQueued","regionOutput","regionWrite"})
                    if (!LegacyTransformer.injected("LegacyNative."+hook))
                        throw new IllegalStateException("缺少旧版原生地形索引挂接 "+hook);
            } catch (ClassNotFoundException | IllegalStateException unavailable) {
                LegacyRuntime.current.error("terrainIndexError",unavailable);
                return;
            }
            // Scan only at the first terrain mount. Keep the disk walk and the
            // journal replay outside the monitor used by native storage writers.
            TerrainOccupancy scanned=TerrainOccupancy.scan(owner.root.resolve("region"));
            Map<Long,BitSet> journal;
            synchronized (LegacyTerrainIndex.class) {
                if (owner!=current) return;
                if (uncertain || !directories.containsKey(owner.root)) scanned.disable();
                owner.index=scanned;
                journal=owner.journal;
                owner.journal=null;
            }
            journal.forEach((region,bits)->{
                int x=region.intValue()<<5, z=(int)(region>>>32)<<5;
                for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1))
                    scanned.occupy(x+(i&31),z+(i>>5));
            });
            for (net.minecraft.world.chunk.Chunk chunk:LegacyAnvil.loaded(world))
                owner.mark(LegacyAnvil.x(chunk),LegacyAnvil.z(chunk));
        }
        memory.terrain.occupancy(owner.index);
    }
}
