import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.PortCall.*;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/** Compiled once on Java 8. Each packaged process has its own server thread, handler,
 * window, receipt book and save callback. No shared Java objects or Minecraft launch. */
final class WorldAccessPairAudit implements AutoCloseable,CapabilitySession.Host,CapabilitySession.Access,
        WorldResources.Host,BoxMigration.Side,SingleCellLedger.World {
    private static final long HOST=ZoneCells.pack(-1,64,3), GUEST=ZoneCells.pack(1,64,3), CLAIM=ZoneCells.pack(12,65,2);
    private static final Resource ITEM=new Resource(Kind.ITEM,"minecraft:stone",64,"");
    private static final Resource WATER=new Resource(Kind.FLUID,"minecraft:water",80,"");
    private static final Resource LAVA=new Resource(Kind.FLUID,"minecraft:lava",100,"");
    private final ExecutorService server=Executors.newSingleThreadExecutor();
    private final PortGenerations devices=new PortGenerations();
    private final OperationBook receipts;
    private final Path world;
    private final boolean guest,classic;
    private final String main;
    private final String local;
    private final String peer;
    private ZoneBoxLink methods;
    private long lastProvider;
    private final NativeSaveBarrier saves;
    private BlockBoxManifest layout;
    private SingleCellLedger cells;
    private Thread thread;
    private CapabilitySession capabilities;
    private int amount=40, water=75, energy=116, mutations, nativeSaves;
    private boolean invoking;
    private volatile int busy;
    private final long started=System.nanoTime();

    WorldAccessPairAudit(Path world,BlockBoxManifest layout,boolean guest,String self,String other,
                         ZoneBoxLink methods,ZoneBoxLink mount) throws Exception {
        this.guest=guest;
        this.world=world;
        this.layout=layout;
        this.main=guest ? other : self;
        this.local=self;
        this.peer=other;
        this.methods=methods;
        classic="1.7.10".equals(self) || "1.7.10".equals(other);
        receipts=new OperationBook(layout,guest);
        receipts.connect(mount.control());
        saves=new NativeSaveBarrier(this,guest ? 1 : 0,3);
        server.submit(() -> {
            thread=Thread.currentThread();
            capabilities=new CapabilitySession(this,this,methods.window(),self,other,receipts);
        }).get(4,TimeUnit.SECONDS);
    }
    private static void check(boolean ok,String what) { if (!ok) throw new AssertionError(what); }
    public boolean special() { return guest; }
    public boolean live() { return true; }
    public boolean available(long pos) { return pos==CLAIM; }
    public boolean loaded(long pos) { return pos==CLAIM; }
    public boolean air(long pos) { return pos==CLAIM; }
    public void load(long pos) { throw new AssertionError("Unexpected ticket"); }
    public boolean proxy(long pos) { throw new AssertionError(); }
    public boolean holdsResources(long pos) { throw new AssertionError(); }
    public boolean peerRetains(long pos) { throw new AssertionError(); }
    public void project(long pos,int flags) { throw new AssertionError(); }
    public Runnable snapshot(long pos) { throw new AssertionError(); }
    public String instance() { return guest ? layout.targetInstanceId() : layout.mainInstanceId(); }
    public BlockBoxManifest manifest() { return layout; }
    public long gameTime() { return 20; }
    public boolean owns(long pos) { return pos==(guest ? GUEST : HOST); }
    public boolean bound(long pos) { return pos==GUEST || pos==HOST; }
    public BlockBoxAutomation.Proxy proxyAt(long pos) { throw new AssertionError("No staged proxy"); }
    public BoxWire.Stock inspect(BoxWire.Stock stock) { throw new AssertionError("No preview"); }
    public boolean ready() { return thread==Thread.currentThread() && !saves.saving(); }
    public PortGenerations generations() { return devices; }
    public CapabilitySession.Access access(long pos) { return owns(pos) ? this : null; }
    public boolean represents(Resource item) { return item.nbt().isEmpty(); }
    public int stackLimit(Resource item) { return 64; }
    public boolean wake(Runnable job) {
        server.execute(() -> {
            long now=System.nanoTime(), phase=(now-started)%50_000_000L;
            int pattern=busy;
            long remaining=Math.abs(pattern)*1_000_000L-phase;
            if (pattern<0) remaining=Math.min(remaining,1_000_000L-phase%1_000_000L);
            long end=now+remaining;
            while (System.nanoTime()<end) LockSupport.parkNanos(Math.max(1,end-System.nanoTime()));
            job.run();
        });
        return true;
    }
    public void nativeScope(boolean entering) {
        requireThread();
        check(invoking!=entering,"Native reentry");
        invoking=entering;
    }
    public Object provider() { return this; }
    public int ports() { return (1<<9) | (2<<3) | (4<<18); }
    public Result invoke(Query q) {
        requireThread();
        check(invoking,"Off-scope capability");
        if (q.kind()==Kind.FLUID) return tank(q);
        if (q.kind()==Kind.ENERGY) return power(q);
        switch (q.method()) {
            case SIZE: return Result.number(12);
            case READ: return Result.resource(ITEM.withAmount(amount));
            case TEST_EXTRACT: case EXTRACT:
                check(q.slot()==11,"Wrong native slot");
                int take=Math.min(q.amount(),amount);
                if (q.writes()) { amount-=take; mutations++; }
                return Result.resource(ITEM.withAmount(take));
            case TEST_INSERT: case INSERT:
                int put=Math.min(28,q.amount());
                if (q.writes()) { amount+=put; mutations++; }
                return Result.number(put);
            default: throw new AssertionError("Unexpected native method");
        }
    }

    private Result tank(Query q) {
        check(q.face()==0 && q.slot()<2,"Wrong fluid face or tank");
        switch (q.method()) {
            case SIZE: return Result.number(2);
            case READ: return Result.resource(q.slot()==0 ? WATER.withAmount(water) : LAVA);
            case TEST_EXTRACT: case EXTRACT:
                check(q.matches(WATER),"Mismatched fluid drain");
                int drained=Math.min(Math.min(q.amount(),water),28);
                if (q.writes()) { water-=drained; mutations++; }
                return Result.resource(WATER.withAmount(drained));
            case TEST_INSERT: case INSERT:
                check(q.matches(WATER),"Unsupported fluid data reached the owner");
                int accepted=Math.min(q.amount(),17);
                if (!q.writes()) return Result.number(accepted);
                water+=accepted;
                mutations++;
                // Only the changed public water balance can prove what was accepted.
                throw new IllegalStateException("fixture failed after partial fill");
            default: throw new AssertionError("Unexpected fluid method");
        }
    }

    private Result power(Query q) {
        check(!classic && q.face()==5,"Unnegotiated energy operation");
        switch (q.method()) {
            case READ: return Result.number(energy);
            case TEST_EXTRACT: case EXTRACT:
                int sent=Math.min(Math.min(q.amount(),energy),9);
                if (q.writes()) { energy-=sent; mutations++; }
                return Result.number(sent);
            case TEST_INSERT: case INSERT:
                int received=Math.min(q.amount(),7);
                if (q.writes()) { energy+=received; mutations++; }
                return Result.number(received);
            default: throw new AssertionError("Unexpected energy method");
        }
    }

    private int actorPush,actorImpulse,actorHurt,actorKill;
    private static ActorBody subject(boolean guest) {
        int side=guest?2:1;
        return new ActorBody(new ActorBody.Key(42,new UUID(1,side),side,0),ActorBody.LIVING|ActorBody.PUSH,42,0,
            "","",.25*side,64,3,new ActorBody.Box(0,64,3,1,66,4),null,0,0,0,0,0,.1f,20,20);
    }

    @Override public ActorCall.Reply perform(ActorCall call,boolean child) {
        requireThread();
        ActorBody target=subject(guest),source=subject(!guest);
        check(call.receiver().equals(target) && call.source().equals(source) && call.addresses(layout,guest),"Entity identity");
        boolean result=true;
        switch(call.method()) {
            case PUSH:
                check(!child && ++actorPush==1,"Repeated push");
                check(capabilities.affect(source,target,ActorCall.Method.VELOCITY,.25,0,0).result(),"Direct velocity");
                break;
            case VELOCITY:
                check(child && ++actorImpulse==1 && call.x()==.25,"Repeated velocity");
                break;
            case HURT:
                check(!child && ++actorHurt==1 && call.x()==4.5 && call.damage().cause().body().equals(source)
                    && call.damage().direct().equals(call.damage().cause())
                    && call.damage().registryName().equals("minecraft:mob_attack"),"Damage identity or amount");
                ActorCall.Reply reply=capabilities.affect(source,target,ActorCall.Method.KILLED,0,0,0);
                check(reply.executed() && !reply.result(),"Lost native kill result");
                break;
            case KILLED:
                check(child && ++actorKill==1,"Repeated kill");
                result=false;
                break;
            default: throw new AssertionError(call.method());
        }
        return new ActorCall.Reply(call.operation(),result,4,target);
    }

    private void checkBalances() {
        requireThread();
        check(actorPush==1 && actorImpulse==1 && actorHurt==1 && actorKill==1,"Lost or repeated entity method");
        check(amount==48 && water==64 && energy==(classic ? 116 : 114)
            && mutations==(classic ? 4 : 6) && !invoking && receipts.idle(),"Unsettled resource balances");
    }

    void exercise() throws Exception {
        server.submit(() -> {
            try {
                long target=guest ? HOST : GUEST;
                long token=capabilities.describe(target).provider();
                check(token>0,"No direction grant");
                lastProvider=token;
                for (int i=0;i<12;i++)
                    check(capabilities.call(target,token,Query.move(Kind.ITEM,2,11,64,null,false,true)).value()==40,
                        "Simulation or ownership changed");
                check(capabilities.call(target,token,Query.move(Kind.ITEM,-1,11,64,ITEM,true,true)).value()==0,"Unsided grant");
                check(capabilities.call(target,token,Query.move(Kind.FLUID,0,0,80,null,false,true)).value()==28,"Fluid result");
                check(capabilities.call(target,token,Query.move(Kind.ENERGY,5,0,90,Resource.energy(90),false,true))
                    .value()==(classic ? 0 : 9),"Energy intersection");
                check(capabilities.call(target,token,Query.move(Kind.ITEM,2,11,20,null,false,false)).value()==20,"Real extraction");
                check(capabilities.call(target,token,Query.move(Kind.ITEM,2,11,64,ITEM,true,false)).value()==28,"Partial insertion");
                check(capabilities.call(target,token,Query.move(Kind.FLUID,0,0,80,WATER,true,true)).value()==17,
                    "Fluid fill simulation");
                check(capabilities.call(target,token,Query.move(Kind.FLUID,0,0,80,
                    new Resource(Kind.FLUID,WATER.id(),80,"unrepresentable"),true,false)).value()==0,"Lost fluid data");
                Result drained=capabilities.call(target,token,Query.move(Kind.FLUID,0,0,80,null,false,false));
                check(WATER.withAmount(28).equals(drained.resource()),"Wrong fluid identity or amount");
                check(capabilities.call(target,token,Query.move(Kind.FLUID,0,0,80,WATER,true,false)).value()==17,
                    "Partial fill was lost or replayed");
                check(capabilities.call(target,token,Query.inspect(Method.READ,Kind.FLUID,0,0)).value()==64
                    && LAVA.equals(capabilities.call(target,token,Query.inspect(Method.READ,Kind.FLUID,0,1)).resource()),
                    "Wrong tank changed");
                check(capabilities.call(target,token,Query.move(Kind.ENERGY,5,0,90,Resource.energy(90),false,false))
                    .value()==(classic ? 0 : 9),"Wrong energy extraction");
                check(capabilities.call(target,token,Query.move(Kind.ENERGY,5,0,90,Resource.energy(90),true,false))
                    .value()==(classic ? 0 : 7),"Wrong energy insertion");
                check(capabilities.call(target,token,Query.inspect(Method.READ,Kind.ENERGY,5,0)).value()==(classic ? 0 : 114),
                    "Wrong remote energy balance");
                ActorBody from=subject(guest),to=subject(!guest);
                ActorDamage.Subject attacker=new ActorDamage.Subject(from,false);
                ActorDamage damage=new ActorDamage("","mob",ActorDamage.SCALES,attacker,attacker,null);
                check(capabilities.affect(to,from,ActorCall.Method.PUSH,0,0,0).result(),"Missing packaged push");
                check(capabilities.affect(to,from,ActorCall.Method.HURT,4.5,0,0,damage).result(),"Missing packaged hit");
                check(!receipts.idle(),"Early save acknowledgement");
            } finally { capabilities.exit(); }
        }).get(8,TimeUnit.SECONDS);
    }

    void disconnectMethods() {
        methods.close();
        check(methods.window().phase()==DirectionWindow.Phase.FENCED,"Old window did not close");
    }

    void renew(ZoneBoxLink link) throws Exception {
        check(link!=null && link.open() && link!=methods && receipts.idle(),"Invalid capability rebind");
        methods=link;
        server.submit(() -> {
            checkBalances();
            capabilities=new CapabilitySession(this,this,link.window(),local,peer,receipts);
        }).get(4,TimeUnit.SECONDS);
    }

    private int refusedDescriptions;
    int refusedDescriptions() { return refusedDescriptions; }

    long probeRenewed(boolean stress) throws Exception {
        long start=System.nanoTime();
        for (int attempt=0;attempt<(stress ? 4 : 1);attempt++) {
            boolean served=server.submit(() -> {
                long target=guest ? HOST : GUEST;
                try {
                    long token=capabilities.describe(target).provider();
                    if (token==0) return false; // No grant. No simulation or mutation has been sent.
                    check(token!=lastProvider,"New connection reused device grant "+token);
                    Query test=Query.move(Kind.ITEM,2,11,64,null,false,true);
                    check(capabilities.call(target,lastProvider,test).value()==0,"Retired grant was accepted");
                    check(capabilities.call(target,token,test).value()==48,"Rejoin changed stock");
                    lastProvider=token;
                    return true;
                } finally { capabilities.exit(); }
            }).get(8,TimeUnit.SECONDS);
            if (served) return System.nanoTime()-start;
            refusedDescriptions++;
            check(methods.open() && methods.window().phase()!=DirectionWindow.Phase.FENCED,
                "Reopened lane failed: "+methods.window().failure());
            // Only the long benchmark permits another independent description query.
            // Include refusals and the interval between callbacks in time to first service.
            if (stress) Thread.sleep(2);
        }
        throw new AssertionError("No provider after reconnect: "+local+" "+methods.window().phase()+" "+capabilities.stats());
    }

    private long startedService;
    void beginService(int pattern) {
        startedService=capabilities.stats().nativeNs();
        busy=pattern;
    }
    void endService() {
        System.out.printf(java.util.Locale.ROOT,"SERVICE %s busy=%d dispatchNs=%d%n",
            local,busy,capabilities.stats().nativeNs()-startedService);
        busy=0;
    }

    private static long heapPeaks() {
        long bytes=0;
        for (java.lang.management.MemoryPoolMXBean pool : java.lang.management.ManagementFactory.getMemoryPoolMXBeans())
            if (pool.getType()==java.lang.management.MemoryType.HEAP) bytes+=pool.getPeakUsage().getUsed();
        return bytes;
    }

    /** Use a synthetic 50 ms period only in this offscreen benchmark. One descriptor
     * and four native simulations exercise the actual socket, codec and callback window. */
    void measure(int pattern,int samples) throws Exception {
        server.submit(() -> {
            long target=guest ? HOST : GUEST;
            long[] latency=new long[samples], admission=new long[samples],roundTrip=new long[samples],
                release=new long[samples],held=new long[samples];
            long initialCalls=capabilities.stats().calls(),waitingSince=0,maxUnserved=0;
            java.util.Random jitter=new java.util.Random(713);
            int accepted=0,refused=0;
            for (int i=-12;i<samples;i++) {
                LockSupport.parkNanos(jitter.nextInt(1_000_000)+100_000);
                DirectionWindow.Stats before=capabilities.stats();
                long begin=System.nanoTime();
                if (i>=0 && waitingSince==0) waitingSince=begin;
                try {
                    long token=capabilities.describe(target).provider();
                    if (i>=0) {
                        maxUnserved=Math.max(maxUnserved,System.nanoTime()-waitingSince);
                        if (token!=0) waitingSince=0;
                    }
                    if (token==0) { if (i>=0) refused++; continue; }
                    for (int j=0;j<4;j++) check(capabilities.call(target,token,
                        Query.move(Kind.ITEM,2,11,64,null,false,true)).value()==48,"Changed a simulated balance");
                } finally { capabilities.exit(); }
                if (i>=0) {
                    latency[accepted]=System.nanoTime()-begin;
                    DirectionWindow.Stats after=capabilities.stats();
                    admission[accepted]=after.admissionNs()-before.admissionNs();
                    roundTrip[accepted]=after.roundTripNs()-before.roundTripNs();
                    release[accepted]=after.releaseNs()-before.releaseNs();
                    held[accepted]=after.heldNs()-before.heldNs();
                    accepted++;
                }
            }
            check(accepted>0 && accepted+refused==samples,"No measured service");
            for (long[] group : new long[][]{latency,admission,roundTrip,release,held})
                java.util.Arrays.sort(group,0,accepted);
            int p95=(int)(accepted*.95),p99=(int)(accepted*.99);
            System.out.printf(java.util.Locale.ROOT,
                "WINDOW %s busy=%d samples=%d refusal=%d p50=%.4f p95=%.4f p99=%.4f max=%.4f admissionMax=%.4f " +
                "admissionP95=%.4f admissionP99=%.4f unservedMax=%.4f roundTripP95=%.4f roundTripP99=%.4f " +
                "releaseP95=%.4f heldP95=%.4f callsWithWarmup=%d heapPoolPeaksBytes=%d ms%n",
                local,pattern,accepted,refused,latency[accepted/2]/1e6,latency[p95]/1e6,
                latency[p99]/1e6,latency[accepted-1]/1e6,admission[accepted-1]/1e6,
                admission[p95]/1e6,admission[p99]/1e6,maxUnserved/1e6,roundTrip[p95]/1e6,roundTrip[p99]/1e6,
                release[p95]/1e6,held[p95]/1e6,capabilities.stats().calls()-initialCalls,heapPeaks());
            return null;
        }).get(35,TimeUnit.SECONDS);
    }

    public Path mainWorld() { return world; }
    public void requireThread() { check(thread==Thread.currentThread(),"Wrong native thread"); }
    public boolean transfersIdle() { return receipts.idle() && capabilities.idle(); }
    public void refresh(BlockBoxManifest value) { layout=value; receipts.geometry(value); }
    public GameVersion.Height mainHeight() { return GameVersion.height(main); }
    public byte[] captureRegion() { throw new AssertionError(); }
    public BoxMigration.Exclusions verifyRegion(byte[] b) { throw new AssertionError(); }
    public void installRegion(byte[] b,BoxMigration.Installation p) { throw new AssertionError(); }
    public void retireRegion(BoxMigration.Exclusions e,BlockBoxManifest n) { throw new AssertionError(); }
    public void seedRegion(byte[] b,BoxMigration.Exclusions e) { throw new AssertionError(); }
    public void saveRegion() throws IOException {
        checkBalances();
        check(saves.writing() && transfersIdle(),"Unsettled native cut");
        saves.request(false);
        nativeSaves++;
    }
    void reserve(UUID id) throws Exception {
        server.submit(() -> {
            cells=new SingleCellLedger(this,this);
            long revision=layout.layoutRevision();
            check(cells.begin(id,revision) && cells.reserve(id,CLAIM,revision),"Placement grant");
            return null;
        }).get(4,TimeUnit.SECONDS);
    }
    void release(UUID id) throws Exception {
        server.submit(() -> {
            cells.release(id);
            check(layout.claimed(CLAIM),"Missing placement");
            return null;
        }).get(4,TimeUnit.SECONDS);
    }
    void place() throws Exception {
        server.submit(() -> {
            BlockBoxManifest next=layout.single(CLAIM,true);
            next.replace(world,layout);
            refresh(next);
            return null;
        }).get(4,TimeUnit.SECONDS);
    }
    void checkpoint() throws Exception {
        server.submit(() -> {
            BoxMigration.refresh(this);
            check(layout.claimed(CLAIM),"Missing memory CAS");
            saves.request(true);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while (saves.pending()) {
                saves.step(transfersIdle());
                check(System.nanoTime()<deadline,"Save stalled "+saves.issue());
                LockSupport.parkNanos(500000L);
            }
            check(saves.saving() && nativeSaves==1 && transfersIdle(),"Save reopened or repeated");
            return null;
        }).get(7,TimeUnit.SECONDS);
    }
    public void close() {
        methods.close();
        receipts.connect(null);
        server.shutdownNow();
    }
}
