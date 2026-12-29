package com.nobodiiiii.nexus.box;

import java.nio.ByteBuffer;

/** Optional process-local binding to the anonymous memory of one authenticated
 * mount. Only the authority gate, positive occupancy and a bounded append log
 * cross it. There are no native Minecraft objects or saved data in this area. */
public interface TerrainMemory {
    long OPEN_FAILED=2;
    int OCCUPY=0, REGION=1, DISABLE=2, SELECT=3, CLAIM=4, DRAIN=5, OWNER=6, CARRIER=7, EXCLUDE=8;
    long created();
    long open();
    byte[] share(long id,int pid,long created);
    long join(byte[] offer);
    long apply(long id,int operation,int x,int z,long value,ByteBuffer data);
    void close(long id);

    static void install(TerrainMemory binding) { TerrainTurn.binding=binding; }
}
