package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.CapabilitySession;
import com.nobodiiiii.nexus.box.WorldResources;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.util.UUID;

/** A native array can gain its first section after the chunk-load notification. */
public final class SectionRebindTest extends ZoneWorld {
    private static final class Column {
        Object section,states;
        void allocate() { section=new Object(); states=new Object(); }
    }

    private SectionRebindTest(Object world) { super(world); }
    @Override void bindSections(ChunkKey key,Object chunk,int first,int end) {
        var column=(Column)chunk;
        if (first<=4 && end>4) sections.bind(key,4,column.section,column.states);
    }
    @Override WorldResources resources() { return null; }
    @Override Object portAt(long pos) { throw new AssertionError(); }
    @Override void retirePort(long pos,long through) {}
    @Override void unloadPorts(int x,int z) {}
    @Override void resetPorts() {}
    @Override void population() { throw new AssertionError(); }
    public CapabilitySession.Access access(long pos) { throw new AssertionError(); }
    public boolean represents(Resource resource) { throw new AssertionError(); }
    public int stackLimit(Resource resource) { throw new AssertionError(); }
    public boolean loaded(Section key) { throw new AssertionError("Unexpected load"); }
    public TerrainCell sample(int x,int y,int z) { throw new AssertionError("Unexpected sampling"); }

    private static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    public static void main(String[] args) {
        var level=new Object();
        var column=new Column();
        var state=new SectionRebindTest(level);
        long at=ZoneCells.pack(2,64,2);
        var device=new Object();
        var zone=ZoneBounds.blockBox(0,64,0,0,64,0);
        ZoneWorld.loaded(level,column,0,0,0,16);
        ZoneWorld.unavailable(level,ZoneProtocol.scope(UUID.randomUUID()),zone,false,1,"1.7.10",() -> state);
        try {
            column.allocate();
            ZoneWorld.changed(level,2,64,2);
            Object oldStates=column.states,oldSection=column.section;
            var scope=ZoneWorld.enterMachine(level);
            try {
                var binding=SectionBindings.reading(oldStates);
                check(binding!=null && binding==SectionBindings.reading(oldSection));
                check(binding.get(0,false)==TerrainCell.UNKNOWN && binding.get(1,false)==null);
                check(!binding.writable(0) && binding.writable(1));
                long token=state.devices.observe(at,device,1<<3);
                column.allocate();
                ZoneWorld.changed(level,1,64,1);
                check(SectionBindings.reading(oldStates)==null && SectionBindings.reading(oldSection)==null);
                check(SectionBindings.reading(column.states)!=null && !state.devices.permits(at,token,device,0,Kind.ITEM));
            } finally { ZoneWorld.exitMachine(scope); }
            var fresh=new Column();
            fresh.allocate();
            ZoneWorld.loaded(level,fresh,0,0,0,16);
            ZoneWorld.unload(level,column,0,0);
            scope=ZoneWorld.enter(level);
            try {
                check(SectionBindings.reading(column.section)==null && SectionBindings.reading(fresh.states)!=null);
                state.raw++;
                try { check(SectionBindings.reading(fresh.states)==null); }
                finally { state.raw--; }
            } finally { ZoneWorld.exit(scope); }
            ZoneWorld.unload(level,fresh,0,0);
            scope=ZoneWorld.enter(level);
            try { check(SectionBindings.reading(fresh.section)==null && SectionBindings.reading(fresh.states)==null); }
            finally { ZoneWorld.exit(scope); }
        } finally { ZoneWorld.detach(level); }
        System.out.println("PASS native late allocation, same-tick section replacement, stale unload, raw scope and device revocation");
    }
}
