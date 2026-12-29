package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;

import java.util.*;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** Repeatable closed-page workload. Durations are combined producer/reader CPU-path wall
 * times per synthetic step, not in-game MSPT, chunk generation time or transport latency. */
public final class TerrainPressureTest {
    private static final ZoneBounds AREA=ZoneBounds.blockBox(-10,60,-10,-2,70,-2);
    private static final State[] STATES=new State[16];
    private static volatile int sink;
    static {
        STATES[0]=AIR_STATE;
        for (int i=1;i<STATES.length;i++) STATES[i]=State.reference("fixture:stone_"+i);
    }
    private static final class World implements TerrainView.Source {
        final int[] edits;
        int reads;
        World(int columns) { edits=new int[columns]; }
        public boolean loaded(Section key) { return true; }
        public TerrainPage.Reader base(Section key) {
            int column=key.x()+32*key.z();
            return i -> {
                reads++;
                return STATES[(i+(key.y()==4 && i==0 ? edits[column] : 0))&15];
            };
        }
        public TerrainCell sample(int x,int y,int z) { throw new AssertionError("Unexpected dynamic access"); }
    }
    private final int columns;
    private final World source;
    private final TerrainView host,peer;
    private final Queue<byte[]> frames=new ArrayDeque<>();
    private long bytes,peak;
    TerrainPressureTest(int columns) {
        this.columns=columns;
        source=new World(columns);
        host=new TerrainView(source,false,AREA,1);
        peer=new TerrainView(new World(0),true,AREA,1);
    }
    private void step() throws Exception {
        host.tick(() -> null,payload -> { bytes+=payload.length; return frames.offer(payload); },List.of());
        peer.tick(frames::poll,payload -> { throw new AssertionError("A first read requested a page"); },List.of());
        peak=Math.max(peak,peer.memory()+host.memory());
    }
    private long[] load() throws Exception {
        for (int i=0;i<columns;i++) host.loaded(i%32,i/32,-4,20);
        long[] times=new long[columns*48+32];
        int n=0;
        while (peer.publishedPages()!=columns*24) {
            if (n>=times.length) throw new AssertionError("Base coverage stalled "+host.stats()+" "+peer.stats());
            long start=System.nanoTime();
            step();
            times[n++]=System.nanoTime()-start;
        }
        for (int i=0;i<columns;i++) for (int sy=-4;sy<20;sy++) {
            var value=peer.read(i%32*16+3,sy*16,i/32*16);
            if (value==null || !value.state().equals(STATES[3])) throw new AssertionError("Missed first read "+i+" / "+sy);
        }
        if (peer.pages()!=0 || host.subscriptions()!=0) throw new AssertionError("Unexpected detail allocation");
        return Arrays.copyOf(times,n);
    }
    private void edit(int count) {
        for (int i=0;i<count;i++) {
            source.edits[i]++;
            host.changed(i%32*16,64,i/32*16);
        }
    }
    private void updates(int width,int rounds) throws Exception {
        var times=new long[rounds];
        long initial=bytes;
        int before=source.reads, ready=0;
        for (int n=0;n<rounds;n++) {
            long start=System.nanoTime();
            edit(width);
            step();
            times[n]=System.nanoTime()-start;
            int visible=0;
            for (int i=0;i<width;i++) {
                int x=i%32*16,z=i/32*16;
                if (peer.status(x,64,z)!=TerrainView.Status.READY) continue;
                if (!peer.read(x,64,z).state().equals(STATES[source.edits[i]&15]))
                    throw new AssertionError("Old state after accepted patch");
                visible++;
            }
            if (visible!=0 && visible!=width) throw new AssertionError("Partial movement group");
            if (visible==width) ready++;
        }
        int recovery=0;
        for (;;) {
            boolean ok=true;
            for (int i=0;i<width;i++) {
                int x=i%32*16,z=i/32*16;
                if (peer.status(x,64,z)!=TerrainView.Status.READY
                    || !peer.read(x,64,z).state().equals(STATES[source.edits[i]&15])) { ok=false; break; }
            }
            if (ok) break;
            if (++recovery>width*3+50) throw new AssertionError("Dense updates never converged");
            step();
        }
        report("edit-"+width,times);
        System.out.printf(" reads=%d bytes=%d readySteps=%d recovery=%d%n",source.reads-before,bytes-initial,ready,recovery);
        if (ready!=rounds || source.reads-before!=rounds*width)
            throw new AssertionError("A bounded edit group was withdrawn or re-sampled");
    }
    private void reads(boolean remote) {
        var times=new long[256];
        int n=0;
        var view=remote ? peer : host;
        for (int warm=-96;warm<times.length;warm++) {
            long start=System.nanoTime();
            for (int i=0;i<4096;i++) {
                var state=view.read(i&15,64+(i>>>8),(i>>>4)&15);
                if (state==null) n+=STATES[i&15].name().length();
                else n+=state.state().name().length();
            }
            if (warm>=0) times[warm]=System.nanoTime()-start;
        }
        sink=n;
        report(remote ? "4096-hot" : "4096-local",times);
        System.out.println();
    }
    private static void report(String name,long[] data) {
        Arrays.sort(data);
        System.out.printf(Locale.ROOT,"%s steps=%d P50=%.4f P95=%.4f P99=%.4f max=%.4f ms",
            name,data.length,data[data.length/2]/1e6,data[(int)(data.length*.95)]/1e6,
            data[(int)(data.length*.99)]/1e6,data[data.length-1]/1e6);
    }
    private void run(boolean stress) throws Exception {
        var times=load();
        report("load",times);
        System.out.printf(" sections=%d bytes=%d%n",peer.publishedPages(),bytes);
        reads(false);
        reads(true);
        updates(1,stress ? 512 : 40);
        updates(stress ? 128 : 24,stress ? 256 : 20);
        long pools=ManagementFactory.getMemoryPoolMXBeans().stream().filter(p -> p.getType()==MemoryType.HEAP)
            .mapToLong(p -> p.getPeakUsage().getUsed()).sum();
        System.out.printf("PASS estimated peak endpoint bytes=%d, sum of JVM heap pool high-water marks=%d%n",peak,pools);
    }
    public static void main(String[] args) throws Exception {
        boolean stress=args.length>0 && args[0].equals("--stress");
        new TerrainPressureTest(stress ? 1024 : 32).run(stress);
    }
}
