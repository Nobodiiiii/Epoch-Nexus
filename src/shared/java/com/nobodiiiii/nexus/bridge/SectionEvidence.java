package com.nobodiiiii.nexus.bridge;

import java.util.*;

/** Exact native serialization of blocks, biome palettes and block entities, independent of stored lighting. */
public final class SectionEvidence {
    final int first, end;
    final Map<Integer,byte[]> data;
    final long bytes;
    public SectionEvidence(int first,int end,Map<Integer,byte[]> data) {
        this.first=first;this.end=end;this.data=data;
        long size=128;
        for(byte[] v:data.values()) size+=64L+v.length;
        this.bytes=size;
    }
    public interface Capture { SectionEvidence get() throws Exception; }
    public BitSet changed(SectionEvidence prior) {
        if(prior==null || first!=prior.first || end!=prior.end) return null;
        BitSet parts=new BitSet(end-first);
        for(int y=first;y<end;y++) if(!Arrays.equals(data.get(y),prior.data.get(y))) {
            parts.set(y - first);
        }
        return parts;
    }
}
