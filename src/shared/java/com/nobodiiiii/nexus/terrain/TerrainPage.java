package com.nobodiiiii.nexus.terrain;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.IntPredicate;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;
import static com.nobodiiiii.nexus.zone.ZoneSpatialIndex.CELLS;

/** Closed 16^3 state page. Nothing in this object points back to native storage.
 * A reader keeps a normal strong reference, including while a newer page is installed. */
public final class TerrainPage {
    @FunctionalInterface public interface Reader {
        Reader AIR = index -> AIR_STATE;
        State get(int index);
    }

    private final TerrainCell[] palette;
    private final byte[] indices;
    private final int bits;
    private final int nonAir, unknown;
    private final long bytes;

    private TerrainPage(TerrainCell[] palette, byte[] indices, int nonAir, int unknown) {
        this.palette = palette;
        this.indices = indices;
        this.nonAir = nonAir;
        this.unknown = unknown;
        bits = width(palette.length);
        long estimate = 96L + indices.length;
        for (var cell : palette) estimate += cell == BASIC_AIR || cell == UNKNOWN ? 8 :
            256L + cell.state().name().length()*2L + cell.state().properties().size()*352L;
        bytes = estimate;
    }

    private static final TerrainPage AIR = new TerrainPage(new TerrainCell[]{BASIC_AIR},new byte[0],0,0);
    private static final TerrainPage MISSING = new TerrainPage(new TerrainCell[]{UNKNOWN},new byte[0],0,CELLS);
    private static int width(int size) { return 32 - Integer.numberOfLeadingZeros(size-1); }

    public int nonAir() { return nonAir; }
    public int unknown() { return unknown; }
    public boolean empty() { return nonAir == 0 && unknown == 0; }
    public long bytes() { return bytes; }
    public int paletteSize() { return palette.length; }
    boolean constant() { return this==AIR || this==MISSING; }

    /** Only the requested index is decoded. No unpacked array or access-ordered map is shared. */
    public TerrainCell get(int i) {
        if (i < 0 || i >= CELLS) throw new IndexOutOfBoundsException();
        return palette[id(i)];
    }

    private int id(int i) {
        if (bits == 0) return 0;
        int bit = i*bits, at = bit >>> 3, shift = bit & 7;
        int word = indices[at] & 255;
        if (shift+bits > 8) word |= (indices[at+1] & 255) << 8;
        if (shift+bits > 16) word |= (indices[at+2] & 255) << 16;
        return (word >>> shift) & ((1 << bits)-1);
    }

    /** Grow the local dictionary in place in the same bit width. A width change only
     * repacks numeric IDs. Compact unused states when the dictionary reaches its budget. */
    TerrainPage patch(int[] positions,State[] values) {
        var dictionary=palette;
        int size=palette.length;
        int[] ids=null;
        int occupied=nonAir, missing=unknown;
        for (int n=0;n<positions.length;n++) {
            int i=positions[n];
            var old=get(i);
            if (old.state().equals(values[n])) continue;
            int index=0;
            while (index<size && !dictionary[index].state().equals(values[n])) index++;
            if (index==size) {
                if (dictionary==palette) dictionary=Arrays.copyOf(palette,size+positions.length);
                dictionary[size++]=TerrainCell.basic(values[n]);
            }
            if (ids==null) ids=new int[positions.length];
            ids[n]=index+1;
            var cell=dictionary[index];
            if (old==UNKNOWN) missing--;
            else if (old!=BASIC_AIR) occupied--;
            if (cell==UNKNOWN) missing++;
            else if (cell!=BASIC_AIR) occupied++;
        }
        if (ids==null) return this;
        if (missing==CELLS) return MISSING;
        if (missing==0 && occupied==0) return AIR;
        if (size!=palette.length) {
            int cost=0;
            for (int i=0;i<size;i++) {
                var state=dictionary[i].state();
                cost+=3+state.name().length()+100*state.properties().size();
            }
            if (size>CELLS || cost>384*1024) {
                var cursor=new int[1];
                return capture(at -> cursor[0]<positions.length && positions[cursor[0]]==at
                    ? values[cursor[0]++] : get(at).state(),null);
            }
            if (dictionary.length!=size) dictionary=Arrays.copyOf(dictionary,size);
        }
        int width=width(size);
        byte[] next=width==bits ? indices.clone() : new byte[CELLS*width/8];
        if (width!=bits && bits!=0) for (int i=0;i<CELLS;i++) put(next,width,i,id(i));
        for (int n=0;n<positions.length;n++) if (ids[n]!=0) put(next,width,positions[n],ids[n]-1);
        return new TerrainPage(dictionary,next,occupied,missing);
    }

    private static void put(byte[] packed,int bits,int i,int index) {
        int bit=i*bits, at=bit>>>3, shift=bit&7;
        int mask=((1<<bits)-1)<<shift, value=index<<shift;
        for (int off=0;off<shift+bits;off+=8,at++)
            packed[at]=(byte)((packed[at]&~(mask>>>off)) | (value>>>off));
    }

    /** On the owner thread only. Non-owned cells never reach the native reader. */
    static TerrainPage capture(Reader raw, IntPredicate owns) {
        if (raw == Reader.AIR && owns == null) return AIR;
        var dictionary = new LinkedHashMap<State,Integer>();
        var ids = new short[CELLS];
        int nonAir = 0, unknown = 0, size = 0;
        State last = null;
        int lastId = -1;
        for (int i=0; i<CELLS; i++) {
            State state = owns == null || owns.test(i) ? Objects.requireNonNull(raw.get(i)) : ANONYMOUS;
            if (state != last) {
                Integer id = dictionary.get(state);
                if (id == null) {
                    size += 3 + state.name().length() + 100 * state.properties().size();
                    if (size > 384*1024) return MISSING;
                    id = dictionary.size();
                    dictionary.put(state,id);
                }
                last = state;
                lastId = id;
            }
            ids[i] = (short)lastId;
            if (state.name().isEmpty()) unknown++;
            else if (!AIR_STATE.equals(state)) nonAir++;
        }
        if (unknown == CELLS) return MISSING;
        if (unknown == 0 && nonAir == 0) return AIR;
        var palette = new TerrainCell[dictionary.size()];
        dictionary.forEach((key,id) -> palette[id] = TerrainCell.basic(key));
        int bits = width(palette.length);
        var packed = new byte[CELLS * bits / 8];
        if (bits > 0) for (int i=0; i<CELLS; i++) put(packed,bits,i,ids[i]);
        return new TerrainPage(palette,packed,nonAir,unknown);
    }

    void write(DataOutputStream out) throws IOException {
        out.writeShort(palette.length);
        for (var cell : palette) TerrainWire.state(out,cell.state());
        out.write(indices);
    }

    static TerrainPage read(DataInputStream in) throws IOException {
        int size = in.readUnsignedShort();
        if (size == 0 || size > CELLS) throw new IOException("Invalid base palette size");
        var palette = new TerrainCell[size];
        for (int i=0; i<size; i++) palette[i] = TerrainCell.basic(TerrainWire.state(in));
        if (size==1) {
            if (palette[0]==BASIC_AIR) return AIR;
            if (palette[0]==UNKNOWN) return MISSING;
            return new TerrainPage(palette,new byte[0],CELLS,0);
        }
        var indices = new byte[CELLS * width(size) / 8];
        in.readFully(indices);
        var page = new TerrainPage(palette,indices,0,0);
        int unknown = 0, occupied = 0;
        for (int i=0; i<CELLS; i++) {
            int id = page.id(i);
            if (id >= size) throw new IOException("Base palette index outside dictionary");
            if (palette[id] == UNKNOWN) unknown++;
            else if (palette[id] != BASIC_AIR) occupied++;
        }
        return new TerrainPage(palette,indices,occupied,unknown);
    }
}
