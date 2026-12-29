import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxPlayerStore;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoundaryBufferState;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.InstanceLock;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.nobodiiiii.nexus.bridge.ItemModelStore;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.terrain.*;
import com.nobodiiiii.nexus.zone.*;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.*;
import java.util.UUID;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Java 8 source compiled against a packaged legacy JAR and run unchanged on either generation. */
public class ReleasePairAudit {
    private static final int SAMPLES=Integer.getInteger("nexus.pair.samples",0);
    private static final long DEADLINE = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAMPLES==0 ? 24 : 180);
    private static final long P = ZoneCells.pack(-1, 64, 3);
    private static final ZonePlayGate.Edge EDGE = new ZonePlayGate.Edge(1, 9);
    private static final String ITEMS = "[{Slot:0b,id:\"minecraft:diamond\",Count:8b,tag:{display:{Name:\"主区\"}}}]";

    private static void check(boolean ok) { if (!ok) throw new AssertionError("Release pair contract"); }
    private static void pause() throws Exception {
        if (System.nanoTime() > DEADLINE) throw new AssertionError("No peer response before deadline");
        Thread.sleep(12);
    }
    private static byte[] read(ZoneBoxLink link) throws Exception {
        byte[] result;
        while ((result = link.poll()) == null) {
            check(link.open());
            pause();
        }
        return result;
    }

    /** Long benchmarks outlive the relay's presence lease. Match the game's
     * discovery heartbeat while leaving the measured server threads independent. */
    private static final class LeaseHeartbeat implements AutoCloseable {
        private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
        private volatile Throwable failure;
        LeaseHeartbeat(LoopbackHub.Instance info,byte[] proof,LoopbackHub.Lease lease) {
            LoopbackHub.Instance hidden=new LoopbackHub.Instance(info.id(),info.version(),info.label(),
                LoopbackHub.Status.HIDDEN,info.loader());
            worker.scheduleWithFixedDelay(() -> {
                try {
                    LoopbackHub.Lease grant=LoopbackHub.discover(hidden,proof);
                    check(grant!=null && lease.session().equals(grant.session()) && lease.peer().equals(grant.peer())
                        && java.security.MessageDigest.isEqual(grant.token(),lease.token()));
                } catch (Exception | AssertionError failed) {
                    failure=failed;
                    worker.shutdown();
                }
            },1,1,TimeUnit.SECONDS);
        }
        public void close() throws Exception {
            worker.shutdown();
            if (!worker.awaitTermination(4,TimeUnit.SECONDS)) {
                worker.shutdownNow();
                throw new AssertionError("Discovery heartbeat stalled");
            }
            if (failure!=null) throw new AssertionError("Benchmark lost its registered lease",failure);
        }
    }

    private static void measure(WorldAccessPairAudit world,ZoneBoxLink channel,boolean caller) throws Exception {
        if (SAMPLES==0) return;
        int id=10;
        for (int busy : new int[] {0,10,-10,30}) {
            BoxWire.State ready=new BoxWire.State(id++,true,true);
            BoxWire.State done=new BoxWire.State(id++,true,true);
            if (caller) {
                check(BoxWire.decode(world.manifest(),read(channel)).equals(ready));
                world.measure(busy,SAMPLES);
                check(channel.send(BoxWire.encode(world.manifest(),done)));
            } else {
                world.beginService(busy);
                check(channel.send(BoxWire.encode(world.manifest(),ready)));
                check(BoxWire.decode(world.manifest(),read(channel)).equals(done));
                world.endService();
            }
        }
    }

    private static void signal(ZoneBoxLink link,BlockBoxManifest layout,int number,boolean sending) throws Exception {
        BoxWire.State state=new BoxWire.State(number,true,true);
        if (sending) check(link.send(BoxWire.encode(layout,state)));
        else check(BoxWire.decode(layout,read(link)).equals(state));
    }

    /** Reopen only the authenticated method channel, keeping the mount, native
     * inventory, provider object, operation receipts and general transport alive. */
    private static void reconnect(WorldAccessPairAudit world,ZoneBoxLink channel,String version,
                                  LoopbackHub.Lease grant,LinkedBlockingQueue<ZoneBoxLink> accepted) throws Exception {
        int count=SAMPLES==0 ? 1 : 32;
        boolean guest=grant!=null;
        long[] open=new long[count], first=new long[count];
        BlockBoxManifest layout=world.manifest();
        signal(channel,layout,39,guest); // Both previous callbacks have now left their windows.
        for (int i=0;i<count;i++) {
            int base=40+4*i;
            world.disconnectMethods();
            signal(channel,layout,base,!guest);
            long t=System.nanoTime();
            ZoneBoxLink next=guest ? LoopbackHub.openCapabilities(grant) : accepted.poll(5,TimeUnit.SECONDS);
            if (guest) open[i]=System.nanoTime()-t;
            world.renew(next);
            signal(channel,layout,base+1,guest);
            if (!guest) first[i]=world.probeRenewed(SAMPLES!=0);
            signal(channel,layout,base+2,!guest);
            if (guest) first[i]=world.probeRenewed(SAMPLES!=0);
            signal(channel,layout,base+3,guest);
        }
        java.util.Arrays.sort(open);
        java.util.Arrays.sort(first);
        int p95=(int)(count*.95);
        System.out.printf(java.util.Locale.ROOT,"RECONNECT %s samples=%d firstP95=%.4f firstMax=%.4f authP95=%.4f authMax=%.4f refusedDescriptions=%d ms%n",
            version,count,first[p95]/1e6,first[count-1]/1e6,open[p95]/1e6,open[count-1]/1e6,world.refusedDescriptions());
    }

    private static BoxWire.Stocks stock(boolean reply) {
        long pos = ZoneCells.pack(1,65,1);
        return new BoxWire.Stocks(java.util.Arrays.asList(
            new BoxWire.Stock(1,pos,Kind.ITEM,-1,reply,reply,reply
                ? Collections.singletonList(new Resource(Kind.ITEM,"minecraft:stone",4096,"")) : Collections.<Resource>emptyList()),
            new BoxWire.Stock(2,pos,Kind.FLUID,0,reply,false,reply
                ? Collections.singletonList(new Resource(Kind.FLUID,"minecraft:water",16000,"")) : Collections.<Resource>emptyList()),
            new BoxWire.Stock(3,pos,Kind.ENERGY,5,reply,false,Collections.<Resource>emptyList())));
    }

    /** Use a different authenticated socket for terrain. A retained hole must not be exported. */
    private static void terrain(BlockBoxManifest manifest, ZoneBoxLink link, boolean guest) throws Exception {
        final TerrainCell state = new TerrainCell(TerrainCell.State.reference("other:frame"),
            Collections.singletonList(TerrainCell.Box.of(0,0,0,1,.375,1)),TerrainCell.WATER,16,0x84,1 | (2<<3) | (4<<18));
        final boolean[] changed = {false};
        TerrainView view = new TerrainView(new TerrainView.Source() {
            public boolean loaded(ZoneSpatialIndex.Section section) { return true; }
            public TerrainPage.Reader base(ZoneSpatialIndex.Section section) {
                return i -> {
                    int x=section.blockX(i), y=section.blockY(i), z=section.blockZ(i);
                    check(guest==manifest.bounds().ownsBlock(x,y,z));
                    return guest && changed[0] && x==-2 && y==64 && z==3 ? TerrainCell.AIR_STATE : state.state();
                };
            }
            public TerrainCell sample(int x, int y, int z) {
                check(guest && manifest.bounds().ownsBlock(x,y,z));
                return changed[0] ? TerrainCell.OPEN : state;
            }
        },guest,manifest.bounds(),manifest.layoutRevision());
        view.loaded(guest ? -1 : 8192,guest ? 0 : -8192,4,5);
        int x=guest ? 8192*16 : -2, z=guest ? -8192*16 : 3;
        while (view.status(x,64,z)!=TerrainView.Status.READY) {
            check(link.open());
            view.tick(link::poll,link::send,Collections.emptyList());
            pause();
        }
        check(view.read(x,64,z).state().equals(state.state()) && view.pages()==0 && view.sampled()==0);
        Presence body = new Presence(731,40,64,-1,41,65,0);
        check(guest || view.read(-1,64,3)==null);
        boolean original = false;
        while (link.open()) {
            if (!guest) {
                TerrainCell cell = view.detail(-2,64,3);
                if (cell.equals(TerrainCell.OPEN)) {
                    check(original && view.peerBodies().contains(body));
                    return;
                }
                if (cell.equals(state)) {
                    check(cell.capabilities(-1)==1 && cell.capabilities(0)==2 && cell.capabilities(5)==4);
                    original = true;
                }
                else check(cell == TerrainCell.UNKNOWN);
            } else if (!changed[0] && view.peerBodies().contains(body)) {
                changed[0] = true;
                view.changed(-2,64,3);
            }
            view.tick(link::poll,link::send,guest || original ? Collections.singletonList(body) : Collections.emptyList());
            pause();
        }
        check(guest && changed[0]);
    }

    public static void main(String[] args) throws Exception {
        boolean main = "host".equals(args[0]);
        Path root = Paths.get(args[1]).toRealPath();
        String version = args[2], other = args[3];
        Path profile = Files.createDirectories(root.resolve(args[0]));
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.initialize(com.nobodiiiii.nexus.bridge.BridgeFiles.class);
        new com.nobodiiiii.nexus.bridge.BridgeFiles(profile.resolve("control"),version);
        // Both VMs export before connecting. Read only after the existing handshake,
        // so nothing about the item cache becomes part of the relay protocol.
        ItemModelStore models = new ItemModelStore(new ItemIconStore(root.resolve("item-icons")));
        ItemMesh.Builder shape = new ItemMesh.Builder(main);
        int sprite = shape.sprite(new Object(),2,2,(x,y) -> 0xff000000 | x | y << 8);
        shape.face(sprite,new float[]{0,0,.25f,0,1, 1,0,.25f,1,1, 1,1,.25f,1,0, 0,1,.25f,0,0},0x123456);
        shape.transform(ItemMesh.Context.GROUND,new float[]{.25f,0,0,0, 0,.25f,0,0, 0,0,.25f,0, 0,.1875f,0,1});
        models.write(ItemIconStore.key(version,"pair","mesh"),shape.build());
        if (!GameVersion.supports(version, GameVersion.Feature.COLUMNS))
            check(GpuBridgeLoader.load(profile, true).available());
        try (InstanceLock lock = InstanceLock.acquire(profile, version)) {
            if (main) host(root, lock.id(), version, other, args[4], args[5]);
            else guest(root, lock.id(), version, other, args[4], args[5]);
        }
        ItemMesh.Snapshot received = models.read(ItemIconStore.key(other,"pair","mesh"));
        check(received.mesh().gui3d != main && received.mesh().groundScale()==.25f
            && received.mesh().faces[0].vertices[2]==.25f && received.mesh().faces[0].colors[0]==0xff563412
            && received.sprites()[0].rgba()[12]==1 && received.sprites()[0].rgba()[13]==1);
    }

    private static void host(Path root, String self, String version, String other, String loader, String peerLoader) throws Exception {
        UUID zone = UUID.randomUUID(), player = UUID.randomUUID(), offer = UUID.randomUUID();
        Path level = Files.createDirectories(root.resolve("pair-world"));
        WorldBinding save = WorldBinding.open(level, version, self);
        Path authority = Files.createDirectories(Paths.get(save.authority));
        try (LoopbackHub hub = new LoopbackHub(version, UUID.randomUUID().toString(), (lease, op, data, rid) -> data)) {
            CompletableFuture<ZoneBoxLink> accepted = new CompletableFuture<>();
            hub.box((lease, link) -> accepted.complete(link));
            CompletableFuture<ZoneBoxLink> environment = new CompletableFuture<>();
            hub.environment((lease, link) -> environment.complete(link));
            while (hub.instances().isEmpty()) pause();
            LoopbackHub.Instance visitor = hub.instances().get(0);
            check(other.equals(visitor.version()) && peerLoader.equals(visitor.loader()));
            JsonObject request = AtomicFiles.objectOf("worldId",save.worldId,"authority",save.authority,
                "scope",ZoneProtocol.scope(zone),"boxNative",level.toString());
            ZoneAccess.preflight(request);
            hub.preflight(visitor.id(),request);
            BlockBoxManifest manifest = new BlockBoxManifest(zone, ZoneBounds.blockBox(-4,60,-6,4,72,6), self,
                visitor.id(),other,BlockBoxManifest.State.CREATING,1,1).activate(ZoneCells.EMPTY.with(P,true));
            manifest.save(level);
            try (LiveMount live=LiveMount.host(level,manifest);
                 ZoneInventoryLoan loan=new ZoneInventoryLoan(authority,offer,player,1)) {
                CompletableFuture<ZoneBoxLink> control=new CompletableFuture<>();
                LinkedBlockingQueue<ZoneBoxLink> methods=new LinkedBlockingQueue<>();
                hub.mount((lease,link) -> { live.attach(link.control()); control.complete(link); });
                hub.capabilities((lease,link) -> methods.add(link));
                new BlockBoxPlayerStore(level,manifest,player).call("zonePlayerStart",AtomicFiles.objectOf(
                    "owner",self,"epoch",1,"playerUuid",player,"state",AtomicFiles.objectOf("playerUuid",player),
                    "safePosition",AtomicFiles.objectOf("x",0)),UUID.randomUUID());
                loan.offer(new ZoneInventoryLoan.Inventory(ITEMS, 0), EDGE);
                request.addProperty("hostVersion",version);
                request.addProperty("hostLoader",loader);
                request.addProperty("boxWire",ZoneBoxLink.VERSION);
                request.addProperty("preparedHandoff",ZoneProtocol.PREPARED_HANDOFF);
                request.addProperty("offer",offer.toString());
                UUID swing = UUID.randomUUID();
                UUID placement = UUID.randomUUID();
                request.addProperty("placement",placement.toString());
                request.addProperty("swing",swing.toString());
                request.addProperty("player",player.toString());
                LoopbackHub.Lease grant = hub.approve(visitor.id(),request);
                check(grant.peer().live() && grant.peer().pid() == InstanceLock.owner(root.resolve("guest")));
                try (ZoneBoxLink channel = accepted.get(9,TimeUnit.SECONDS)) {
                    check(channel.send(BoxWire.encode(manifest,new BoxWire.State(1,true,true))));
                    try (ZoneBoxLink cells = environment.get(9,TimeUnit.SECONDS)) { terrain(manifest,cells,false); }
                    check(channel.send(BoxWire.encode(manifest,stock(false))));
                    check(stock(true).equals(BoxWire.decode(manifest,read(channel))));
                    Endpoint source = new Endpoint(self,1,65,1), target = new Endpoint(visitor.id(),1,65,1);
                    Resource stack = stock(true).values().get(0).samples().get(0);
                    Transfer tx = new Transfer(UUID.randomUUID(),zone,manifest.geometryRevision(),manifest.scopeEpoch(),source,target,stack);
                    BoundaryBufferState.TransferResult reserved = BoundaryBufferState.proxy(source).insert(stack).state().debit(tx);
                    BoxWire.Request push = new BoxWire.Request(offer,target,tx,Next.CREDIT_TARGET,reserved.receipt());
                    check(channel.send(BoxWire.encode(manifest,push)));
                    BoxWire.Response response = (BoxWire.Response) BoxWire.decode(manifest, read(channel));
                    check(response.id().equals(offer) && response.result().receipt().amount()==1500);
                    check(reserved.state().finish(response.result().receipt()).state().items().get(0).amount()==2596);
                    check(BoxWire.decode(manifest, read(channel)).equals(new BoxWire.State(2,true,true)));
                    ZoneInventoryLoan.Entry returned = loan.read();
                    check(returned.phase() == ZoneInventoryLoan.Phase.RETURNED && returned.acted()
                        && returned.inventory().selected() == 3 && ITEMS.equals(returned.inventory().items()));
                    loan.settled();
                    try (ZoneInventoryLoan attack = new ZoneInventoryLoan(authority,swing,player,1)) {
                        attack.useActionSlot(zone);
                        attack.offer(returned.inventory(),new ZonePlayGate.Edge(1,10),13);
                        check(channel.send(BoxWire.encode(manifest,new BoxWire.State(3,true,true))));
                        check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(4,true,true)));
                        ZoneInventoryLoan.Entry result = attack.read();
                        check(result.phase()==ZoneInventoryLoan.Phase.RETURNED && result.attackSpent()
                            && result.digResult()==ZoneDigInput.Result.REMOVED
                            && result.attackTicks()==13 && result.inventory().equals(returned.inventory()));
                        attack.settled();
                        check(attack.read()==null);
                    }
                    try (ZoneBoxLink lane=methods.poll(4,TimeUnit.SECONDS); ZoneBoxLink mount=control.get(4,TimeUnit.SECONDS);
                         WorldAccessPairAudit world=new WorldAccessPairAudit(level,manifest,false,version,other,lane,mount)) {
                        check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(5,true,true)));
                        world.exercise();
                        measure(world,channel,true);
                        try (ZoneInventoryLoan building=new ZoneInventoryLoan(authority,placement,player,1)) {
                            building.offer(returned.inventory());
                            check(channel.send(BoxWire.encode(manifest,new BoxWire.State(6,true,true))));
                            measure(world,channel,false);
                            reconnect(world,channel,version,null,methods);
                            check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(21,true,true)));
                            world.reserve(placement);
                            check(channel.send(BoxWire.encode(manifest,new BoxWire.State(22,true,true))));
                            check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(7,true,true)));
                            check(building.read().acted());
                            world.release(placement);
                            building.settled();
                        }
                        world.checkpoint();
                        check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(8,true,true)));
                    }
                    hub.revoke();
                }
            }
            check(BlockBoxManifest.load(level,zone).claimed(ZoneCells.pack(12,65,2)));
        }
    }

    private static void guest(Path root, String self, String version, String other, String loader, String peerLoader) throws Exception {
        LoopbackHub.Instance instance = new LoopbackHub.Instance(self, version, "fixture", LoopbackHub.Status.MENU, loader);
        LoopbackHub.Standby standby = new LoopbackHub.Standby();
        byte[] proof = LoopbackHub.secret();
        LoopbackHub.Lease lease = null;
        while (lease == null) {
            pause();
            try { lease = LoopbackHub.discover(instance, proof, standby); }
            catch (ConnectException | SocketTimeoutException | NoSuchFileException notReady) {
                // Discovery can race the listening socket on Windows. The deadline
                // above still applies and an authentication rejection is fatal.
            }
        }
        JsonObject data = lease.settings();
        check(other.equals(data.get("hostVersion").getAsString()) && peerLoader.equals(data.get("hostLoader").getAsString())
            && lease.peer().live()
            && lease.peer().pid() == InstanceLock.owner(root.resolve("host")));
        Path authority = Paths.get(data.get("authority").getAsString());
        UUID zone = UUID.fromString(data.get("scope").getAsString().substring(5));
        Path level=Paths.get(data.get("boxNative").getAsString());
        try (ZoneBoxLink mount=LoopbackHub.openMount(lease);
             LiveMount memory=LiveMount.peer(level,zone,mount.control());
             ZoneBoxLink methods=LoopbackHub.openCapabilities(lease)) {
            BlockBoxManifest manifest = BlockBoxManifest.load(level,zone);
            check(manifest.bounds().retained().contains(P) && self.equals(manifest.targetInstanceId()));
            UUID player = UUID.fromString(data.get("player").getAsString()), offer = UUID.fromString(data.get("offer").getAsString());
            try (ZoneBoxLink channel = LoopbackHub.openBox(lease);
                 ZoneInventoryLoan loan = new ZoneInventoryLoan(authority, offer, player, 1)) {
                check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(1,true,true)));
                try (ZoneBoxLink cells = LoopbackHub.openEnvironment(lease)) { terrain(manifest,cells,true); }
                check(stock(false).equals(BoxWire.decode(manifest,read(channel))));
                check(channel.send(BoxWire.encode(manifest,stock(true))));
                BoxWire.Request push = (BoxWire.Request) BoxWire.decode(manifest, read(channel));
                check(push.action()==Next.CREDIT_TARGET && push.proof().amount()==4096);
                Receipt accepted = new Receipt(push.transfer(),ReceiptState.CREDITED,1500);
                check(channel.send(BoxWire.encode(manifest,new BoxWire.Response(push.id(),Observation.confirmed(accepted)))));
                ZoneInventoryLoan.Entry granted = loan.claimInventory(EDGE);
                check(granted != null && granted.inventory().items().equals(ITEMS) && loan.claimInventory(EDGE) == null);
                loan.returned(new ZoneInventoryLoan.Inventory(ITEMS, 3),true,0,true);
                check(channel.send(BoxWire.encode(manifest,new BoxWire.State(2,true,true))));
                check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(3,true,true)));
                try (ZoneInventoryLoan attack = new ZoneInventoryLoan(authority,UUID.fromString(data.get("swing").getAsString()),player,1)) {
                    attack.useActionSlot(zone);
                    while (attack.read()==null) pause();
                    ZonePlayGate.Edge click = new ZonePlayGate.Edge(1,10);
                    ZoneInventoryLoan.Entry swing = attack.claim(click);
                    check(swing != null && swing.attackTicks()==13 && !swing.attackSpent() && attack.claim(click)==null);
                    attack.returned(swing.inventory(),true,0,false,true,ZoneDigInput.Result.REMOVED);
                    check(channel.send(BoxWire.encode(manifest,new BoxWire.State(4,true,true))));
                }
                try (WorldAccessPairAudit world=new WorldAccessPairAudit(level,manifest,true,version,other,methods,mount)) {
                    check(channel.send(BoxWire.encode(manifest,new BoxWire.State(5,true,true))));
                    try (LeaseHeartbeat heartbeat=SAMPLES==0 ? null : new LeaseHeartbeat(instance,proof,lease)) {
                        measure(world,channel,false);
                        check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(6,true,true)));
                        world.exercise();
                        measure(world,channel,true);
                        reconnect(world,channel,version,lease,null);
                    }
                    try (ZoneInventoryLoan building=new ZoneInventoryLoan(authority,UUID.fromString(data.get("placement").getAsString()),player,1)) {
                        while (building.read()==null) pause();
                        ZoneInventoryLoan.Entry claim=building.claim();
                        check(claim!=null);
                        check(channel.send(BoxWire.encode(manifest,new BoxWire.State(21,true,true))));
                        check(BoxWire.decode(manifest,read(channel)).equals(new BoxWire.State(22,true,true)));
                        world.place();
                        building.returned(claim.inventory(),true);
                        check(channel.send(BoxWire.encode(manifest,new BoxWire.State(7,true,true))));
                    }
                    world.checkpoint();
                    check(channel.send(BoxWire.encode(manifest,new BoxWire.State(8,true,true))));
                    while (channel.open()) pause();
                }
            }
        }
    }
}
