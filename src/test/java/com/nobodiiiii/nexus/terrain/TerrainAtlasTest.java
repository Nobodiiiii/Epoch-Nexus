package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;
import static com.nobodiiiii.nexus.terrain.TerrainView.Status.*;

public final class TerrainAtlasTest {
    private static final State STONE = new State("minecraft:stone",Map.of());
    private static final State DIRT = new State("minecraft:dirt",Map.of());
    private static final int X = -8_000_000;
    private static final Section MIXED = new Section(X>>4,4,-1);
    private static final ZoneBounds AREA = ZoneBounds.blockBox(X+1,64,-16,X+5,65,-14)
        .withCells(ZoneCells.EMPTY.with(ZoneCells.pack(X+3,64,-16),true));

    private static final class World implements TerrainView.Source {
        ZoneBounds area = AREA;
        final boolean special;
        final Map<Long,State> entries = new HashMap<>();
        int captures, reads, dynamic;
        boolean air, online = true, bound = true;
        int invalidations;
        long port=Long.MIN_VALUE;
        int revoked;
        public void providerChanged(int x,int y,int z) { revoked++; }
        Runnable validate;
        public boolean online() { return online; }
        public boolean bound(ZoneBounds bounds,int x,int z) { return bound; }
        public void invalidated(Section key) {
            invalidations++;
            if (validate!=null) validate.run();
        }
        World(boolean special) { this.special = special; }
        void put(int x,int y,int z,State id) { entries.put(ZoneCells.pack(x,y,z),id); }
        public boolean loaded(Section section) { return true; }
        public TerrainPage.Reader base(Section key) {
            captures++;
            if (air) return TerrainPage.Reader.AIR;
            return i -> {
                int x = key.blockX(i), y = key.blockY(i), z = key.blockZ(i);
                check(area.ownsBlock(x,y,z)==special,"A parked block was exported");
                reads++;
                return entries.getOrDefault(ZoneCells.pack(x,y,z),AIR_STATE);
            };
        }
        public TerrainCell sample(int x,int y,int z) {
            dynamic++;
            check(area.ownsBlock(x,y,z)==special,"A projected state was sampled");
            State id = entries.get(ZoneCells.pack(x,y,z));
            if (port==ZoneCells.pack(x,y,z)) return new TerrainCell(id,FULL,OPAQUE,0,0x66,1<<9,907);
            return id==null ? OPEN : new TerrainCell(id,FULL,OPAQUE,0,0x66);
        }
    }

    private final World main = new World(false), peer = new World(true);
    private final TerrainView a = new TerrainView(main,false,AREA,1);
    private final TerrainView b = new TerrainView(peer,true,AREA,1);
    private final Queue<byte[]> ab = new ArrayDeque<>(), ba = new ArrayDeque<>();
    private void tick() throws Exception {
        a.tick(ba::poll,ab::offer,List.of());
        b.tick(ab::poll,ba::offer,List.of());
    }
    private void until(BooleanSupplier ready) throws Exception {
        for (int i=0;i<500;i++) {
            if (ready.getAsBoolean()) return;
            tick();
        }
        throw new AssertionError(a.stats()+" / "+b.stats());
    }

    private void mixed() throws Exception {
        peer.put(X+1,64,-16,STONE);
        peer.put(X+2,64,-16,ANONYMOUS);
        peer.put(X+4,64,-16,State.reference("test:opaque"));
        peer.put(X+3,64,-16,DIRT); // Parked in the peer chunk.
        main.put(X+3,64,-16,STONE);
        a.loaded(MIXED.x(),MIXED.z(),4,5);
        b.loaded(MIXED.x(),MIXED.z(),4,5);
        until(() -> a.publishedPages()==1 && b.publishedPages()==1);
        check(a.pages()==0 && b.pages()==0 && a.subscriptions()+b.subscriptions()==0,"Unexpected subscription");
        check(peer.reads==29 && main.reads==4096-29,"Mixed ownership counts");
        check(a.read(X+1,64,-16).state().equals(STONE) && !a.read(X+1,64,-16).detailed(),"First state was not published");
        check(a.read(X+2,64,-16)==UNKNOWN && a.status(X+2,64,-16)==MISSING,"Missing became air");
        check(a.read(X+3,64,-16)==null && b.read(X+3,64,-16).state().equals(STONE),"Native single block lost");
        check(!a.read(X+4,64,-16).state().exact() && a.read(X+5,64,-16).has(AIR),"Approximation promoted to exact");
        check(a.status(X+3,64,-16)==LOCAL && a.status(X+1,64,-16)==READY,"Read status");
        var first = a.section(MIXED);
        check(first.nonAir(i -> false)==-1 && first.surface(1,0,i -> false)==0
            && first.surface(2,0,i -> false)==-2,"Empty/height fast paths disagreed");
        int[] count = {0};
        check(!first.visit((i,cell) -> {
            count[0]++;
            check(Objects.equals(cell,a.read(MIXED.blockX(i),MIXED.blockY(i),MIXED.blockZ(i))),"Inconsistent traversal");
        }) && count[0]==4096,"Incomplete page approved");
        tick();
        check(ab.isEmpty() && ba.isEmpty() && a.pages()+b.pages()==0 && main.dynamic+peer.dynamic==0,"Cold read requested data");
        peer.put(X+2,64,-16,AIR_STATE);
        b.changed(X+2,64,-16);
        until(() -> a.status(X+2,64,-16)==READY);
        check(first.get(2)==UNKNOWN && a.section(MIXED).nonAir(i -> i==3)==3,"Pinned mixed page changed");
        check(a.detail(X+1,64,-16)==UNKNOWN,"Basic state invented a shape");
        until(() -> a.detail(X+1,64,-16).detailed());
        var detail = a.section(MIXED);
        check(detail.get(1).light()==0x66 && peer.dynamic==29,"Detail did not use owner thread");
        peer.put(X+1,64,-16,DIRT);
        b.changed(X+1,64,-16);
        until(() -> a.read(X+1,64,-16).state().equals(DIRT));
        check(detail.get(1).state().equals(STONE),"Dynamic patch modified a pinned page");
        System.out.println("PASS mixed native, exact, named, air and unknown cells, first read, pinned traversal and counts");
    }

    private void life() throws Exception {
        var at = new Section(12345,4,-12345);
        main.air = true;
        a.loaded(at.x(),at.z(),4,5);
        until(() -> b.publishedPages()==1);
        check(b.section(at).nonAir(i -> {throw new AssertionError();})==0 && main.reads==0,"Air fast path");
        long generation = b.section(at).generation();
        main.air = false;
        int x=at.blockX(0), z=at.blockZ(0);
        main.put(x,64,z,STONE);
        a.changed(x,64,z);
        a.tick(()->null,ignored->false,List.of());
        main.put(x,64,z,DIRT);
        a.changed(x,64,z);
        a.tick(()->null,ab::offer,List.of());
        byte[] old = ab.peek();
        until(() -> b.read(x,64,z).state().equals(DIRT));
        a.unload(at.x(),at.z());
        until(() -> b.status(x,64,z)==UNLOADED);
        ab.add(old);
        tick();
        check(b.status(x,64,z)==UNLOADED,"A delayed frame resurrected the unloaded chunk");
        a.loaded(at.x(),at.z(),4,5);
        until(() -> b.status(x,64,z)==READY);
        check(b.section(at).generation()>generation,"Column load generation did not advance");
        for (int i=0; i<105; i++) {
            b.read(x,64,z);
            b.tick(()->null,ba::offer,List.of());
        }
        check(b.status(x,64,z)==EXPIRED && b.read(x,64,z)==UNKNOWN,"Repeated reads renewed stale data");
        until(() -> b.status(x,64,z)==READY);
        var height = new TerrainView(peer,true,AREA,1,GameVersion.height("1.7.10"));
        check(height.status(x,-1,z)==OUT_OF_HEIGHT && height.read(x,-1,z)==UNKNOWN && height.pages()==0,"Height error");
        check(height.ready(x,-1,z,x,-1,z) && height.pages()==0 && !UNKNOWN.has(AIR|OPAQUE|HAZARD) && !UNKNOWN.detailed(),
            "A missing page asserted a physical property");
        System.out.println("PASS uniform air, no ticket, blocked output, unload, stale frame, reload and expiry");
    }

    private static void codec() throws Exception {
        for (int count : new int[]{1,2,3,5,11,31,63,123,250,511,900,2000,4096}) {
            State[] states = new State[count];
            for (int i=0; i<count; i++) states[i] = State.reference("sample:state_"+i);
            var page = TerrainPage.capture(i -> states[i%count],null);
            var bytes = new ByteArrayOutputStream();
            page.write(new DataOutputStream(bytes));
            var copy = TerrainPage.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
            check(copy.paletteSize()==count && copy.nonAir()==4096 && copy.unknown()==0,"Palette counts");
            for (int i=0; i<4096; i++) check(copy.get(i).state().equals(states[i%count]),"Bad packed index");
            int[] changed={0,1,7,8,31,53,1023,1701,4095};
            State[] edits=new State[changed.length];
            for (int i=0;i<changed.length;i++) edits[i]=states[(changed[i]+1)%count];
            var patched=copy.patch(changed,edits);
            for (int i=0;i<4096;i++) {
                int expected=Arrays.binarySearch(changed,i)<0 ? i : i+1;
                check(patched.get(i).state().equals(states[expected%count]) && copy.get(i).state().equals(states[i%count]),
                    "Patch corrupted an adjacent index or a pinned version, palette size "+count);
            }
            if (count==1) check(bytes.size()<40,"Uniform state allocated an index array");
            if (count==3) {
                byte[] broken = bytes.toByteArray();
                broken[broken.length-1] = -1;
                try {
                    TerrainPage.read(new DataInputStream(new ByteArrayInputStream(broken)));
                    throw new AssertionError("Accepted invalid state index");
                } catch (IOException expected) {}
            }
        }
        System.out.println("PASS closed base page wire, all palette widths and invalid index");
    }

    private void move() throws Exception {
        var left = new Section(5,4,0);
        var right = new Section(6,4,0);
        main.put(95,64,0,STONE);
        a.loaded(5,0,4,5);
        a.loaded(6,0,4,5);
        until(() -> b.publishedPages()==2);
        var pinned = b.section(left);
        peer.validate = () -> {
            var p = b.section(left);
            var q = b.section(right);
            check(p.get(15)!=UNKNOWN && q.get(0)!=UNKNOWN || p.get(15)==UNKNOWN && q.get(0)==UNKNOWN,
                "Consumer observed one half of a movement");
            check(!(p.get(15).state().equals(STONE) && q.get(0).state().equals(STONE)),"Duplicated floor");
        };
        main.put(95,64,0,AIR_STATE);
        main.put(96,64,0,STONE);
        a.changed(95,64,0);
        a.changed(96,64,0);
        until(() -> b.section(left).get(15).has(AIR) && b.section(right).get(0).state().equals(STONE));
        check(peer.invalidations>=2 && pinned.get(15).state().equals(STONE),"Missed dependent or rewrote pinned data");
        peer.validate = null;
        peer.online = false;
        check(b.status(95,64,0)==OFFLINE && b.read(95,64,0)==UNKNOWN && b.section(left).get(15)==UNKNOWN,
            "Disconnected reader fell back to the parked world");
        check(b.read(X+1,64,-16)==null,"Disconnected local block was intercepted");
        System.out.println("PASS grouped movement and consumer invalidation, old-page lifetime, disconnected ownership");
    }

    private void plots() throws Exception {
        ZoneBounds area = ZoneBounds.blockBox(0,63,0,15,63,15);
        var plot = area.onPlot(UUID.randomUUID());
        main.area = peer.area = plot;
        a.relayout(plot,2);
        b.relayout(plot,2);
        peer.put(0,63,0,STONE);
        b.loaded(0,0,3,4);
        var floor = new Section(0,3,0);
        until(() -> a.status(0,63,0)==READY);
        check(a.section(floor).surface(0,0,i -> false)==15,"Initial moving ground");
        peer.put(0,63,0,AIR_STATE);
        b.changed(0,63,0);
        until(() -> a.section(floor).surface(0,0,i -> false)==-1);
        peer.put(0,63,0,STONE);
        b.changed(0,63,0);
        until(() -> a.section(floor).surface(0,0,i -> false)==15);
        main.bound = false;
        check(a.status(0,63,0)==UNBOUND && a.read(0,63,0)==UNKNOWN && a.section(floor).surface(0,0,i->false)==-2,
            "Reused storage retained a pose-based grant");
        var replacement = area.onPlot(UUID.randomUUID());
        peer.put(0,63,0,DIRT);
        main.area = peer.area = replacement;
        a.relayout(replacement,3);
        main.bound = true;
        check(a.status(0,63,0)==MISSING,"New plot inherited the previous UUID");
        b.relayout(replacement,3);
        until(() -> a.status(0,63,0)==READY);
        check(a.read(0,63,0).state().equals(DIRT) && main.invalidations>=2,"Lost moving ground invalidation");
        System.out.println("PASS plot floor first read, remove/replace and storage UUID fence");
    }

    private static void devices() {
        var epochs = new com.nobodiiiii.nexus.box.PortGenerations();
        var kind = com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind.ITEM;
        long pos = ZoneCells.pack(-1,65,1);
        Object old = new Object(), replacement = new Object();
        int mask = 1<<3;
        long first = epochs.observe(pos,old,mask);
        check(epochs.observe(pos,old,mask)==first && epochs.permits(pos,first,old,0,kind)
            && !epochs.permits(pos,first,old,-1,kind) && !epochs.permits(pos,first,old,1,kind),"Directional generation");
        check(epochs.revoke(pos) && !epochs.permits(pos,first,old,0,kind),"Retained a removed provider");
        long reinserted = epochs.observe(pos,old,mask);
        long swapped = epochs.observe(pos,replacement,mask);
        check(first!=reinserted && swapped!=reinserted && !epochs.permits(pos,reinserted,replacement,0,kind),
            "Same-name replacement retained the old generation");
        epochs.unload(-1,0);
        check(!epochs.permits(pos,swapped,replacement,0,kind),"Provider survived unload");
    }

    private void repair() throws Exception {
        int x=128,y=64,z=16;
        main.put(x,y,z,STONE);
        a.loaded(x>>4,z>>4,4,5);
        until(() -> b.status(x,y,z)==READY);
        main.put(x,y,z,DIRT);
        a.changed(x,y,z);
        until(() -> b.read(x,y,z).state().equals(DIRT));
        var held=b.section(new Section(x>>4,4,z>>4));
        main.put(x,y,z,AIR_STATE);
        a.changed(x,y,z);
        a.tick(ba::poll,ab::offer,List.of());
        var missed=java.nio.ByteBuffer.wrap(ab.element());
        check(missed.get(0)==8 && missed.getLong(37)<0 && missed.get(45)==0,"Expected a versioned cell patch");
        missed.putLong(46,1); // an obsolete baseline in a valid, newer envelope
        b.tick(ab::poll,ba::offer,List.of());
        check(b.status(x,y,z)==MISSING && !ba.isEmpty(),"Mismatched delta became visible");
        until(() -> b.status(x,y,z)==READY);
        check(b.read(x,y,z).has(AIR) && held.get(0).state().equals(DIRT) && b.heldBytes()>0,
            "Repair lost a reader's previous immutable version");
        System.out.println("PASS stale delta withdrawal, bounded repair and retained-reader budget");
    }

    private void sparse() throws Exception {
        int x=160,y=64,z=16;
        main.port=ZoneCells.pack(x,y,z);
        main.put(x,y,z,STONE);
        a.loaded(10,1,4,5);
        until(() -> b.status(x,y,z)==READY);
        until(() -> b.detail(x,y,z).provider()==907);
        int sampled=main.dynamic,reads=main.reads;
        main.put(x+7,y,z,DIRT);
        a.changed(x+7,y,z);
        until(() -> b.detail(x+7,y,z).state().equals(DIRT));
        check(main.reads==reads+1 && main.dynamic-sampled<=7 && peer.revoked==0 && b.detail(x,y,z).provider()==907,
            "Unrelated edit reset an entire provider page");
        main.port=Long.MIN_VALUE;
        main.put(x,y,z,AIR_STATE);
        a.changed(x,y,z);
        until(() -> peer.revoked>0);
        check(peer.revoked==1 && b.detail(x,y,z).provider()==0,"Removed provider still exposed");
        for (int i=0;i<96;i++) a.loaded(30+i,0,4,5);
        for (int i=0; i<600 && b.publishedPages()<97; i++) {
            main.put(x,y,z,(i&1)==0 ? STONE : DIRT);
            a.changed(x,y,z);
            tick();
        }
        check(b.publishedPages()==97,"Repeated writes starved a distant first load");
        System.out.println("PASS one-cell sampling, selective lease invalidation and fair cold-load progress");
    }

    public static void main(String[] args) throws Exception {
        codec();
        new TerrainAtlasTest().mixed();
        new TerrainAtlasTest().life();
        new TerrainAtlasTest().move();
        new TerrainAtlasTest().plots();
        new TerrainAtlasTest().repair();
        new TerrainAtlasTest().sparse();
        devices();
    }
    private static void check(boolean ok,String why) { if (!ok) throw new AssertionError(why); }
}
