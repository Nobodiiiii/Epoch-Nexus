package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.Random;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** Compare every cell with the current owner's native array after two independently
 * advancing endpoints have drained a burst of edits, unloads and layout changes. */
public final class TerrainConvergenceTest {
    private static final int COLUMNS=8;
    private static final ZoneBounds AREA=ZoneBounds.blockBox(1,65,1,13,77,13);
    private final State[] palette=new State[33];
    private final Random edits=new Random(123721), network=new Random(72019);
    private int reads, reloads, blocked, writes;

    private final class Endpoint implements TerrainView.Source {
        final boolean special;
        final State[][] nativeStates=new State[COLUMNS][ZoneSpatialIndex.CELLS];
        final Queue<byte[]> wire=new ArrayDeque<>();
        final TerrainView view;

        Endpoint(boolean special) {
            this.special=special;
            view=new TerrainView(this,special,AREA,1);
            for (int c=0;c<COLUMNS;c++) {
                // Alternate small and wide dictionaries. Sparse writes can change their bit width.
                for (int i=0;i<nativeStates[c].length;i++)
                    nativeStates[c][i]=palette[edits.nextInt((c&1)==0 ? 3 : palette.length)];
                view.loaded(c,0,4,5);
            }
        }
        public boolean loaded(Section key) {
            return key.x()>=0 && key.x()<COLUMNS && key.y()==4 && key.z()==0;
        }
        private State raw(int x,int y,int z) {
            if (view.bounds().ownsBlock(x,y,z)!=special) throw new AssertionError("Projected re-export");
            return nativeStates[x>>4][ZoneSpatialIndex.local(x,y,z)];
        }
        public TerrainPage.Reader base(Section key) {
            return i -> raw(key.blockX(i),key.blockY(i),key.blockZ(i));
        }
        public TerrainCell sample(int x,int y,int z) {
            State value=raw(x,y,z);
            return value==AIR_STATE ? OPEN : new TerrainCell(value,FULL,OPAQUE,0,0x66);
        }
        void step(Endpoint other,boolean congested) throws Exception {
            view.tick(other.wire::poll,bytes -> {
                if (congested && (wire.size()>=4 || network.nextInt(4)==0)) {
                    blocked++;
                    return false;
                }
                return wire.add(bytes);
            },List.of());
        }
        void change() {
            int c=edits.nextInt(COLUMNS);
            var key=new Section(c,4,0);
            if (edits.nextInt(18)==0) {
                view.unload(c,0);
                view.loaded(c,0,4,5);
                reloads++;
            }
            int count=1+edits.nextInt(edits.nextInt(9)==0 ? 450 : 9);
            for (int n=0;n<count;n++) {
                int i=edits.nextInt(ZoneSpatialIndex.CELLS);
                int x=key.blockX(i), y=key.blockY(i), z=key.blockZ(i);
                if (edits.nextInt(14)==0) view.detail(x,y,z);
                if (view.bounds().ownsBlock(x,y,z)!=special) continue;
                nativeStates[c][i]=palette[edits.nextInt(palette.length)];
                view.changed(x,y,z);
                writes++;
            }
        }
        void verify(Endpoint owner) {
            for (int c=0;c<COLUMNS;c++) {
                var key=new Section(c,4,0);
                var page=view.section(key);
                for (int i=0;i<ZoneSpatialIndex.CELLS;i++) {
                    int x=key.blockX(i),y=key.blockY(i),z=key.blockZ(i);
                    TerrainCell one=view.read(x,y,z), all=page==null ? null : page.get(i);
                    if (!Objects.equals(one,all)) throw new AssertionError("Point/section mismatch "+key+" "+i);
                    if (view.bounds().ownsBlock(x,y,z)==special) {
                        if (one!=null) throw new AssertionError("Native override "+key+" "+i);
                    } else {
                        State expected=owner.nativeStates[c][i];
                        if (one==null || one==UNKNOWN || (expected==AIR_STATE ? !one.has(AIR) : !expected.equals(one.state())))
                            throw new AssertionError("Layout "+view.layout()+" caller="+special+" key="+key+" i="+i
                                +" expected="+expected+" observed="+one+" "+view.stats()+" owner="+owner.view.stats());
                    }
                    reads++;
                }
            }
        }
    }

    private void run(int rounds) throws Exception {
        palette[0]=AIR_STATE;
        for (int i=1;i<palette.length;i++) palette[i]=State.reference("probe:material_"+i);
        Endpoint a=new Endpoint(false), b=new Endpoint(true);
        for (int round=0;round<rounds;round++) {
            for (int t=0;t<20;t++) {
                a.change();
                b.change();
                if (edits.nextBoolean()) a.step(b,true);
                if (edits.nextBoolean()) b.step(a,true);
            }
            ZoneCells cells=ZoneCells.EMPTY;
            for (int n=0;n<12;n++) cells=cells.with(ZoneCells.pack(16+edits.nextInt((COLUMNS-1)*16),
                64+edits.nextInt(16),edits.nextInt(16)),true);
            var next=AREA.withCells(cells);
            Endpoint first=edits.nextBoolean() ? a : b, second=first==a ? b : a;
            first.view.relayout(next,round+2);
            // A layout fence can arrive before the last frames of the previous revision.
            for (int delay=edits.nextInt(6);delay>0;delay--) {
                a.change();
                b.change();
                a.step(b,true);
                b.step(a,true);
            }
            second.view.relayout(next,round+2);
            for (int n=0;n<45;n++) {
                a.step(b,false);
                b.step(a,false);
            }
            a.verify(b);
            b.verify(a);
        }
        if (blocked==0 || reloads==0 || writes==0) throw new AssertionError("Incomplete terrain load");
        System.out.printf("PASS %d point/section pairs, %d ownership revisions, %d reloads, %d writes, %d send refusals%n",
            reads,rounds,reloads,writes,blocked);
    }
    public static void main(String[] args) throws Exception {
        new TerrainConvergenceTest().run(List.of(args).contains("--stress") ? 64 : 8);
    }
}
