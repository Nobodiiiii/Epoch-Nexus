package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

public final class TerrainViewTest {
    private static final ZoneBounds AREA = ZoneBounds.blockBox(-3,48,-3,3,66,3);
    private static final State STATE = new State("minecraft:stone", Map.of());
    private static final TerrainCell WALL = new TerrainCell(STATE, FULL, OPAQUE, 0, 0x46);
    private static final TerrainCell COMPLEX = new TerrainCell(ANONYMOUS, List.of(
        Box.of(0,0,0,.5,.5,1),Box.of(.5,0,0,1,1.5,1)), WATER | LAND, 11, 0xcf);
    private static void check(boolean value, String why) { if (!value) throw new AssertionError(why); }

    private static final class World implements TerrainView.Source {
        boolean special;
        boolean localPlot;
        @Override public boolean localColumn(ZoneBounds bounds, int x, int z) {
            return localPlot && x >= 1279999 && x <= 1280001 && z >= 1279999 && z <= 1280001;
        }
        ZoneBounds area = AREA;
        final Map<Long,TerrainCell> changes = new HashMap<>();
        final Set<Section> unloaded = new HashSet<>();
        int samples, firstColumn, retired;
        public void providerChanged(int x,int y,int z) { retired++; }
        World(boolean special) { this.special = special; }
        public boolean loaded(Section section) { return !unloaded.contains(section); }
        public TerrainCell sample(int x, int y, int z) {
            check(area.ownsBlock(x,y,z) == special, "Attempt to re-export remote cell");
            if (samples++ == 0) firstColumn = x >> 4;
            return changes.getOrDefault(ZoneCells.pack(x,y,z), y < 64 ? WALL : OPEN);
        }
    }

    private static final class Pair {
        final World home = new World(false), away = new World(true);
        final TerrainView a = new TerrainView(home,false,AREA,1), b = new TerrainView(away,true,AREA,1);
        final Queue<byte[]> forward = new ArrayBlockingQueue<>(2), reverse = new ArrayBlockingQueue<>(2);
        List<Presence> bodies = List.of();
        void tick() throws Exception {
            a.tick(reverse::poll,forward::offer,List.of());
            b.tick(forward::poll,reverse::offer,bodies);
        }
        void until(BooleanSupplier condition) throws Exception {
            for (int i=0; i<1500; i++) {
                if (condition.getAsBoolean()) return;
                tick();
            }
            throw new AssertionError("View did not converge: " + a.stats() + " " + b.stats());
        }
    }

    private static void demand() throws Exception {
        var p = new Pair();
        for (int i=0; i<1000; i++) p.b.prefetch(80+i%16,63,80);
        check(p.b.pages()==27, "Shared 3x3 warm area, three layers");
        p.b.prefetch(96,63,80);
        check(p.b.pages()==36, "Only nine more sections after one horizontal step");
        p.a.prefetch(128,63,128);
        check(p.a.pages()==0, "All native sections skipped");
        p.bodies = List.of(new Presence(42,80,64,80,81,65,81));
        check(p.b.read(81,63,81) == UNKNOWN && p.a.read(0,64,0) == UNKNOWN, "No fabricated loaded air");
        check(p.b.read(0,64,0) == null && p.a.read(81,63,81) == null, "Native delegate");
        check(p.b.read(-1250000,75,-14800) == UNKNOWN && p.b.pages()==37, "Arbitrary long-distance demand");
        check(p.home.samples==0 && p.away.samples==0, "Query triggered an immediate remote call");
        p.until(() -> p.b.read(81,63,81).equals(WALL) && p.a.read(0,64,0).equals(OPEN)
            && p.b.read(-1250000,75,-14800).equals(OPEN) && p.a.peerBodies().equals(p.bodies));
        check(Presence.aim(p.a.peerBodies(),new Point(80.5,64.5,76),new Point(0,0,1),5) == 42, "Roaming aim hint");
        check(Presence.aim(p.a.peerBodies(),new Point(80.5,64.5,76),new Point(0,0,1),3) == null, "Aim reach");
        p.until(() -> p.home.samples == 37 * 4096);
        for (int i=0; i<10; i++) p.tick();
        int scans = p.home.samples;
        for (int i=0; i<20000; i++) check(p.b.read(81,63,81).equals(WALL), "Lost cached page");
        p.tick();
        check(p.home.samples == scans, "Static reads republished the same section");
        p.home.changes.put(ZoneCells.pack(81,63,81),COMPLEX);
        for (int i=0; i<400; i++) p.a.changed(81,63,81);
        // y=63 and its upper neighbour belong to different sections, possibly different capture slices.
        p.until(() -> p.b.read(81,63,81).equals(COMPLEX) && p.home.samples-scans >= 7);
        check(p.home.samples-scans==7, "Coalesced edits and six neighbours");
        check(p.b.read(81,63,81).block()==15 && p.b.read(81,63,81).sky()==12, "Light components");
        var section = new Section(5,3,5);
        p.home.unloaded.add(section);
        p.a.unload(5,5);
        p.until(() -> p.b.read(81,63,81)==UNKNOWN);
        check(!p.b.ready(81,63,81,82,64,82), "A missing floor must suspend the body");
        p.home.unloaded.clear();
        p.until(() -> p.b.ready(81,63,81,82,64,82));
        check(p.b.read(81,63,81).equals(COMPLEX), "Reacquired stale terrain");
        p.bodies=List.of();
        for (int i=0; i<380; i++) p.tick();
        check(p.a.pages()==0 && p.b.pages()==0 && p.a.subscriptions()==0 && p.b.subscriptions()==0
            && p.b.memory()==0 && p.a.peerBodies().isEmpty(), "Idle interest release");
        System.out.println("PASS demand union, distant reads, no foreign sampling, dynamic changes, unload, expiry");
    }

    private static void ports() throws Exception {
        var p = new Pair();
        long pos = ZoneCells.pack(100,65,100);
        var first = new TerrainCell(State.reference("fixture:device"),FULL,OPAQUE,0,0x89,1 | (2<<3) | (4<<18));
        var next = new TerrainCell(first.state(),FULL,OPAQUE,0,0x89,1<<6);
        p.home.changes.put(pos,first);
        p.until(() -> first.equals(p.b.read(100,65,100)));
        int baseline = p.home.samples;
        p.home.changes.put(pos,next);
        for (int i=0;i<200;i++) {
            p.a.tileChanged(100,65,100);
            p.a.tileChanged(130,65,100);
        }
        p.until(() -> next.equals(p.b.read(100,65,100)));
        check(p.home.samples == baseline+1 && p.away.retired==1, "Unsubscribed or duplicate provider recheck");
        var replacement = new TerrainCell(next.state(),next.collision(),next.flags(),next.fluid(),next.light(),next.ports(),73);
        p.home.changes.put(pos,replacement);
        p.a.tileChanged(100,65,100);
        p.until(() -> replacement.equals(p.b.read(100,65,100)));
        check(p.away.retired==2,"Same mask and identity retained an old device");
        p.a.unload(6,6);
        p.home.unloaded.add(new Section(6,4,6));
        p.until(() -> p.b.read(100,65,100)==UNKNOWN);
        check(p.away.retired==3,"Provider handle survived source unload");
        System.out.println("PASS coalesced side changes and invalidation on owner unload");
    }

    private static void pressure() throws Exception {
        var p = new Pair();
        for (int i=0; i<500; i++) p.b.prefetch(80+i*64,64,32);
        check(p.b.pages()<4096 && p.b.read(-40,64,16)==UNKNOWN && p.b.pages()>3000,"No foreground reserve");
        for (int i=0; i<128; i++)
            p.a.interest(TerrainWire.WANT,new TerrainWire.Request(new Section(5+i,4,5),i+1),0);
        p.a.interest(TerrainWire.DEMAND,new TerrainWire.Request(new Section(90,4,5),86),0);
        for (int i=0;i<100 && p.home.samples==0;i++) p.a.tick(()->null,packet->false,List.of());
        check(p.home.firstColumn==90,"An existing cold subscription was not promoted");
    }

    private static TerrainWire.Request demandOne(TerrainView view) throws IOException {
        check(view.detail(81,63,81)==UNKNOWN,"Stale detail leaked before a new baseline");
        var request=new TerrainWire.Request[1];
        var messages=new ArrayDeque<byte[]>();
        view.tick(() -> null,messages::offer,List.of());
        for (var packet : messages) TerrainWire.receive(packet,1,new TerrainWire.Receiver() {
            public void interest(int kind,TerrainWire.Request id,long applied) {
                if (kind==TerrainWire.DEMAND) request[0]=id;
            }
            public void bodies(List<Presence> bodies) { throw new AssertionError(); }
            public void page(TerrainWire.Request id,long seq,long time,BitSet mask,TerrainCell[] cells) { throw new AssertionError(); }
        });
        check(request[0]!=null,"Lost demand after an invalid confirmation");
        return request[0];
    }

    private static void detailReceipts() throws IOException {
        var view=new Pair().b;
        var cells=new TerrainCell[4096];
        Arrays.fill(cells,WALL);
        long now=System.currentTimeMillis();
        var first=demandOne(view);
        view.page(first,1,now,null,cells);
        view.confirm(first,2,now);
        view.confirm(first,1,now-10000);
        check(view.detail(81,63,81)==WALL,"Duplicate reset a valid page");
        view.confirm(first,4,now);
        var second=demandOne(view);
        check(!second.equals(first),"Gap retained the original subscription");
        view.page(first,3,now,null,cells);
        check(view.detail(81,63,81)==UNKNOWN,"Retired packet reinstated stale detail");
        view.page(second,1,now,null,cells);
        view.confirm(second,2,now-1);
        var third=demandOne(view);
        view.page(third,1,now-10000,null,cells);
        var fourth=demandOne(view);
        view.page(fourth,1,now,null,cells);
        view.confirm(fourth,2,now+60000);
        var last=demandOne(view);
        view.page(last,1,now,null,cells);
        check(view.detail(81,63,81)==WALL,"Could not restore a new detail baseline");
        System.out.println("PASS missing detail patch, duplicate, stale reply, clock regression and fresh baseline");
    }

    private static void delayed() throws Exception {
        var p = new Pair();
        p.b.read(81,63,81);
        p.b.tick(p.forward::poll,p.reverse::offer,List.of());
        // Delay the completed baseline, then change an already sampled native cell.
        for (int i=0; i<200 && p.home.samples<4096; i++)
            p.a.tick(p.reverse::poll,packet->false,List.of());
        check(p.home.samples==4096,"Incomplete cold page");
        p.home.changes.put(ZoneCells.pack(81,63,81),COMPLEX);
        p.a.changed(81,63,81);
        p.until(() -> p.b.read(81,63,81).equals(COMPLEX));
        p.home.changes.clear();
        for (int i=0; i<820; i++) {
            p.b.read(81,63,81);
            p.tick();
        }
        check(p.b.read(81,63,81).equals(WALL),"Missed out-of-band lighting/shape refresh");
        check(p.home.samples<3*4096,"Stable, renewed page was resampled every tick");
        System.out.println("PASS foreground reserve, promotion, backpressure, delayed shape/light refresh");
    }

    private static void visibleActors() {
        var behind = ZoneBounds.blockBox(-2,60,-30,2,70,-24);
        var camera = new ZoneCameraMath.CameraFramePacket(1,new ZoneCameraMath.Vec3(0,64,0),
            0,0,0,70,.05f,48,640,360,0,1,1,1,behind);
        var bodies = new ArrayList<Presence>();
        for (int i=0;i<60;i++) bodies.add(new Presence(i,0,64,12,1,65,13));
        var groups = Presence.group(bodies);
        var crop = ZoneCameraMath.actorArea(camera,groups);
        check(groups.size()==1 && crop!=null && crop.left>0 && crop.left<320 && crop.right>320 && crop.right<640
            && crop.top<180 && crop.bottom>180,"Incorrect herd crop");
        var stamped = new ZoneCameraMath.CameraFramePacket(2,camera.position,0,0,0,70,.05f,48,640,360,0,
            1,1,1,behind,null,behind,crop);
        check(ZoneCameraMath.peerArea(camera,false)==null && ZoneCameraMath.peerArea(stamped,false)==crop,
            "Invisible zone suppressed the donor mob");
        check(ZoneCameraMath.scissor(stamped)==null && !stamped.liveBounds.ownsBlock(0,64,12),"Actor granted terrain ownership");
        check(ZoneCameraMath.actorArea(camera,List.of(new Presence(1,0,64,-10,1,65,-9)))==null,"Actor behind the camera");
        check(ZoneCameraMath.actorArea(camera,List.of(new Presence(1,0,64,80,1,65,81)))==null,"Actor beyond far plane");
        var near = ZoneCameraMath.actorArea(camera,List.of(new Presence(2,0,64,0,1,65,1)));
        check(near!=null && near.left==0 && near.right==640,"Near-plane clipping");
        var eye = new Point(.5,64.5,0);
        var direction = new Point(0,0,1);
        bodies.add(new Presence(77,0,64,3,1,65,4));
        check(Presence.aim(bodies,eye,direction,16)==77 && Presence.aim(bodies,eye,direction,2)==null,"Blocked or wrong actor");
        System.out.println("PASS off-zone actors, independent donor crop, herd grouping and blocked aim");
    }

    private static void unchanged() throws Exception {
        var p = new Pair();
        p.until(() -> p.b.read(81,63,81).equals(WALL));
        int before = p.home.samples;
        var changed = ZoneBounds.blockBox(0,60,0,1,65,1);
        p.home.area=p.away.area=changed;
        p.a.relayout(changed,2);
        p.b.relayout(changed,2);
        for (int i=0;i<24;i++) p.tick();
        check(p.home.samples==before && p.b.read(81,63,81).equals(WALL),"Distant layout edit recaptured an unchanged section");
        var key = new Section(5,3,5);
        var pos = ZoneCells.pack(81,63,81);
        p.home.changes.put(pos,WALL.lit(2,14));
        for (int i=0;i<1000;i++) p.a.lighting(key);
        p.until(() -> p.b.read(81,63,81).block()==14);
        check(p.home.samples==before+4096,"Light notifications did not coalesce");
        // The producer sent a patch and adopted the next layout before the receiver read it.
        p.home.changes.put(pos,COMPLEX);
        p.a.changed(81,63,81);
        for (int i=0;i<100 && p.forward.isEmpty();i++) p.a.tick(p.reverse::poll,p.forward::offer,List.of());
        check(!p.forward.isEmpty(),"No pending correction");
        p.home.area=p.away.area=AREA;
        p.a.relayout(AREA,3);
        p.b.relayout(AREA,3);
        p.until(() -> p.b.read(81,63,81).equals(COMPLEX));
        // Y=63 touches the unrequested section above. Only five neighbours lie on this page.
        check(p.home.samples==before+8192+6,"Missing receipt failed to invalidate old terrain");
        System.out.println("PASS unchanged subscriptions, light coalescing and in-flight patch across a layout change");
    }

    private static void relayout() throws Exception {
        var p = new Pair();
        check(p.a.ready(9,64,9,10,65,10), "Unrelated mixed cell suspended native creature");
        check(!p.a.ready(0,63,0,1,64,1), "Remote occupancy must trigger real interest");
        p.until(() -> p.a.ready(0,63,0,1,64,1));
        check(p.a.read(0,63,0).equals(WALL), "Mixed column");
        ZoneBounds changed = ZoneBounds.blockBox(96,0,0,97,90,1);
        p.b.changed(0,63,0);
        p.b.tick(p.forward::poll,p.reverse::offer,List.of());
        p.home.area=p.away.area=changed;
        p.a.relayout(changed,2);
        p.b.relayout(changed,2);
        check(p.a.read(0,63,0)==null && p.b.read(0,63,0)==UNKNOWN, "Ownership changed");
        p.until(() -> p.b.read(0,63,0).equals(WALL) && p.a.read(96,63,0).equals(WALL));
        var empty = ZoneBounds.emptyBox(0,64,0);
        p.a.relayout(empty,3);
        p.b.relayout(empty,3);
        check(p.a.read(96,63,0)==null, "Retired cell remained remote");
        System.out.println("PASS terrain revision fences, mixed sections and stale patches");
    }

    private static void wire() throws Exception {
        var id = new TerrainWire.Request(new Section(-1,0,0),1);
        var page = new TerrainCell[4096];
        Arrays.fill(page,WALL);
        byte[] uniform = TerrainWire.page(1,id,1,null,page);
        check(uniform.length < 80,"Uniform compression");
        var view = new Pair().b;
        for (int length=0; length<uniform.length; length++) {
            try { TerrainWire.receive(Arrays.copyOf(uniform,length),1,view); throw new AssertionError("Truncation"); }
            catch (IOException expected) {}
        }
        try { TerrainWire.receive(Arrays.copyOf(uniform, uniform.length+1),1,view); throw new AssertionError("Trailing bytes"); }
        catch (IOException expected) {}
        var rng = new Random(771);
        for (int variants : new int[]{2,3,7,31,240,257,1024,4096}) {
            for (int n=0;n<page.length;n++) {
                int v = rng.nextInt(variants);
                page[n] = new TerrainCell(ANONYMOUS,EMPTY,LAND | WATER,1+v/256,v%256);
            }
            byte[] bytes = TerrainWire.page(1,id,1,null,page);
            TerrainWire.receive(bytes,1,new TerrainWire.Receiver(){
                public void interest(int kind, TerrainWire.Request key, long applied) { throw new AssertionError(); }
                public void bodies(List<Presence> bodies) { throw new AssertionError(); }
                public void page(TerrainWire.Request key,long sequence,long time,BitSet indices,TerrainCell[] cells) {
                    check(indices==null && key.equals(id) && Arrays.equals(cells,page),"Packed palette values");
                }
            });
        }
        try { Box.of(Double.NaN,0,0,1,1,1); throw new AssertionError("NaN shape"); }
        catch (IllegalArgumentException expected) {}
        System.out.println("PASS uniform and 1-12 bit palettes, malformed traffic, finite bounds");
    }

    private static void network(boolean column) throws Exception {
        String old = System.getProperty("nexus.hubPort");
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort", Integer.toString(socket.getLocalPort()));
        }
        String session = UUID.randomUUID().toString();
        try (var hub = new LoopbackHub("1.20.1",session,(lease, op, data, id)->{throw new AssertionError("Unexpected JSON RPC");})) {
            var peer = new LoopbackHub.Instance("guest","1.18.2","Fixture",LoopbackHub.Status.MENU);
            var accept = new CompletableFuture<ZoneBoxLink>();
            hub.environment((lease,link)->accept.complete(link));
            var resources = new CompletableFuture<ZoneBoxLink>();
            hub.box((lease,link)->resources.complete(link));
            var proof = LoopbackHub.secret();
            LoopbackHub.discover(peer,proof);
            var settings = AtomicFiles.objectOf(column ? "columnNative":"boxNative","fixture",
                "scope",ZoneProtocol.scope(UUID.randomUUID()),"boxWire",ZoneBoxLink.VERSION);
            if (column) {
                hub.approve(peer.id(),settings);
                try {
                    LoopbackHub.openBox(LoopbackHub.discover(peer,proof)).close();
                    throw new AssertionError("Column without resource grant");
                } catch (IOException expected) { check(!resources.isDone(),"Unsolicited resource stream"); }
                hub.revoke();
                LoopbackHub.discover(peer,proof);
                settings.addProperty("resourceHost","host");
                settings.addProperty("resourceEpoch",5);
            }
            hub.approve(peer.id(), settings);
            var grant = LoopbackHub.discover(peer,proof);
            try {
                LoopbackHub.openEnvironment(new LoopbackHub.Lease(peer.id(),session,LoopbackHub.secret(),grant.settings(),grant.peer())).close();
                throw new AssertionError("Unauthenticated section query");
            } catch (IOException expected) { check(!accept.isDone(),"Unauthenticated link admitted"); }
            try (var guest=LoopbackHub.openEnvironment(grant); var host=accept.get(2,TimeUnit.SECONDS);
                 var queries=LoopbackHub.openBox(grant); var answers=resources.get(2,TimeUnit.SECONDS)) {
                check(queries.scope().equals(host.scope()) && answers.scope().equals(guest.scope()),"Mismatched resource scope");
                var p = new Pair();
                var deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
                while (p.b.read(20501,60,10) == UNKNOWN && System.nanoTime()<deadline) {
                    p.a.tick(host::poll,host::send,List.of());
                    p.b.tick(guest::poll,guest::send,List.of());
                    Thread.sleep(1);
                }
                check(p.b.read(20501,60,10).equals(WALL),"Live section over loopback");
                hub.revoke();
                while ((host.open() || guest.open() || queries.open() || answers.open()) && System.nanoTime()<deadline) Thread.sleep(1);
                check(!host.open() && !guest.open() && !queries.open() && !answers.open(),"Revoked links");
            }
        } finally {
            if (old == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort",old);
        }
        System.out.println("PASS authenticated " + (column ? "column" : "box") + " environment stream and revoke");
    }

    private static void displayChanges() throws Exception {
        var p = new Pair();
        var section = new Section(0,3,0);
        assert p.a.displayRevision(new Section(32,3,32)) == 0 && p.a.pages() == 0;
        p.until(() -> p.a.displayRevision(section) != 0);
        long first = p.a.displayRevision(section);
        assert p.a.read(0,63,0).equals(WALL);
        p.away.changes.put(ZoneCells.pack(0,63,0),OPEN);
        p.b.changed(0,63,0);
        p.until(() -> p.a.displayRevision(section) != first);
        assert p.a.read(0,63,0).equals(OPEN);
        p.away.unloaded.add(section);
        p.b.unload(0,0);
        p.until(() -> p.a.displayRevision(section) == 0);
    }

    private static void guestPlot() {
        var p = new Pair();
        int x = 20_480_000;
        p.away.localPlot = true;
        assert p.b.read(x,64,x) == null;
        assert p.b.ready(x,63,x,x+1,65,x+1);
        p.b.prefetch(x,64,x);
        assert p.b.pages() == 0;
        assert p.b.read(x+32,64,x) == UNKNOWN;
        p.away.localPlot = false;
        assert p.b.read(x,64,x) == UNKNOWN;
    }

    public static void main(String[] args) throws Exception {
        guestPlot();
        displayChanges();
        wire();
        demand();
        ports();
        pressure();
        detailReceipts();
        delayed();
        visibleActors();
        unchanged();
        relayout();
        network(false);
        network(true);
    }
}
