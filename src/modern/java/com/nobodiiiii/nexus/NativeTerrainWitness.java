package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.TerrainSession.Projection;
import com.nobodiiiii.nexus.bridge.WorldExtras;
import io.netty.buffer.Unpooled;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Equality proof for a canonical native projection. A miss always runs the full reconciliation. */
final class NativeTerrainWitness {
    private static final int BUDGET=32*1024*1024;
    private static final class Entry {
        final WorldExtras.BiomeResidual residual;
        final byte[] bytes;
        long revision;
        Entry(Projection projection,byte[] bytes) {
            residual=projection.residual;revision=projection.revision;this.bytes=bytes;
        }
    }
    private final LinkedHashMap<ChunkKey,Entry> entries=new LinkedHashMap<>();
    private final FriendlyByteBuf scratch=new FriendlyByteBuf(Unpooled.buffer(8192));
    private int retained;

    private boolean eligible(LevelChunk chunk,Projection projection) {
        return projection.revision>0 && (projection.residual==null || projection.residual.biomeEdits==null)
                && chunk.getBlockEntitiesPos().isEmpty();
    }
    private ByteBuffer sections(LevelChunk chunk) {
        scratch.clear();
        scratch.writeInt(chunk.getMinSection());
        for(LevelChunkSection section:chunk.getSections()) section.write(scratch);
        return scratch.nioBuffer();
    }
    synchronized void admit(ChunkKey key,LevelChunk chunk,Projection projection) {
        forget(key);
        if(!eligible(chunk,projection)) return;
        ByteBuffer nativeBytes=sections(chunk);
        if(nativeBytes.remaining()>BUDGET) return;
        while(retained+nativeBytes.remaining()>BUDGET || entries.size()>=2048)
            forget(entries.keySet().iterator().next());
        byte[] copy=new byte[nativeBytes.remaining()]; nativeBytes.get(copy);
        entries.put(key,new Entry(projection,copy)); retained+=copy.length;
    }
    synchronized boolean unchanged(ChunkKey key,LevelChunk chunk,Projection projection) {
        Entry entry=entries.get(key);
        return entry!=null && entry.revision==projection.revision && entry.residual==projection.residual
                && eligible(chunk,projection) && ByteBuffer.wrap(entry.bytes).equals(sections(chunk));
    }
    synchronized void advance(ChunkKey key,Projection projection,long revision) {
        Entry entry=entries.get(key);
        if(entry!=null && entry.revision==projection.revision && entry.residual==projection.residual)
            entry.revision=revision;
    }
    synchronized void forget(ChunkKey key) {
        Entry previous=entries.remove(key);
        if(previous!=null) retained-=previous.bytes.length;
    }
    synchronized void close() { entries.clear(); scratch.release(); }

    /** For a newly published baseline, compare every converted native cell and quart sample. */
    static boolean matches(LevelChunk chunk,TerrainTransfer.Prepared target) {
        if(!chunk.getBlockEntitiesPos().isEmpty() || !target.entities.isEmpty()) return false;
        int min=target.source.y0, end=min+target.source.sizeY;
        int index=0;
        for(int y=min;y<end;y++) {
            LevelChunkSection section=chunk.getSection(chunk.getSectionIndex(y));
            for(int z=0;z<16;z++) for(int x=0;x<16;x++)
                if(section.getBlockState(x,y&15,z)!=target.cells[index++]) return false;
        }
        int quartX=target.source.chunkX*4,quartZ=target.source.chunkZ*4;
        for(int y=min>>2;y<end>>2;y++) for(int z=0;z<4;z++) for(int x=0;x<4;x++) {
            int cell=((y-(min>>2))*16+z*4)*16+x*4;
            if(!chunk.getNoiseBiome(quartX+x,y,quartZ+z).equals(target.biomes.get(target.appliedBiomes[cell]))) return false;
        }
        return true;
    }
}
