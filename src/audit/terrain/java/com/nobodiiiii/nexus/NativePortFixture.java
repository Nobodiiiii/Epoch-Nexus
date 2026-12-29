package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryBufferState;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.VirtualPorts;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import java.util.Collections;

/** A remote public stock sample with no local balance. Used against the native loader handlers. */
public final class NativePortFixture implements VirtualPorts.Lease {
    public boolean open=true, writable=true;
    public int pulls, changes;
    public BoundaryBufferState outgoing,incoming;
    public int[] routes;
    public long[] expiry;
    public java.util.function.Function<com.nobodiiiii.nexus.box.PortCall.Query,com.nobodiiiii.nexus.box.PortCall.Result> direct;
    public long position() { return 0; }
    public String instance() { return "host"; }
    public long gameTime() { return 10; }
    public boolean machineTick() { return direct!=null; }
    public com.nobodiiiii.nexus.box.PortCall.Result invoke(com.nobodiiiii.nexus.box.PortCall.Query query) {
        return direct==null || incoming!=null && incoming.hasCustody() ? null : direct.apply(query);
    }
    public int ports() { return (1 << 9) | (2 << 3) | (4 << 18); }
    public boolean active() { return open; }
    public boolean writable() { return open && writable; }
    public boolean exposes(int face,int bit) { return open && (TerrainCell.capabilities(ports(),face) & bit)!=0; }
    public BoxWire.Stock stock(Kind kind,int face) {
        if (!exposes(face,1<<kind.ordinal())) return null;
        Resource sample = kind == Kind.ITEM ? new Resource(kind,"minecraft:stone",7,"")
            : kind == Kind.FLUID ? new Resource(kind,"minecraft:water",150,"") : Resource.energy(90);
        return new BoxWire.Stock(1,position(),kind,face,true,writable(),Collections.singletonList(sample));
    }
    public void pull(int face, Resource sample) { pulls++; }
    public void changed(BoundaryBufferState out,BoundaryBufferState in,int[] routes,long[] expiry) {
        changes++;
        outgoing=out;
        incoming=in;
        this.routes=routes.clone();
        this.expiry=expiry.clone();
    }
}
