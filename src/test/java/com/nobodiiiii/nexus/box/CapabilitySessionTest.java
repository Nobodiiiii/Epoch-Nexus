package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.*;

public final class CapabilitySessionTest {
    private static final long DEVICE=ZoneCells.pack(-1,64,2);
    private static final String ITEM="minecraft:stone";
    private static final Resource STONE=new Resource(Kind.ITEM,ITEM,64,"");
    private static final int PORTS=1<<9 | 2<<3 | 4<<18;
    private static final BlockBoxManifest AREA = new BlockBoxManifest(UUID.randomUUID(),
        ZoneBounds.blockBox(-2,63,1,3,67,4),"main","other","1.12.2",BlockBoxManifest.State.ACTIVE,1,2);
    private static void check(boolean ok,String why) { if (!ok) throw new AssertionError(why); }

    static final class World implements WorldResources.Host,CapabilitySession.Host,CapabilitySession.Access,AutoCloseable {
        final ActorWindowChecks.Endpoint actors=new ActorWindowChecks.Endpoint(this);
        @Override public com.nobodiiiii.nexus.actor.ActorCall.Reply perform(
                com.nobodiiiii.nexus.actor.ActorCall call,boolean child) {
            return actors.perform(call,child);
        }
        final ExecutorService worker=Executors.newSingleThreadExecutor();
        final boolean guest;
        final PortGenerations generations=new PortGenerations();
        CapabilitySession session;
        final OperationBook receipts;
        Thread thread;
        int calls, units=40, descriptions, scope;
        volatile boolean loaded=true;
        Object device=new Object(), handler=new Object();

        World(boolean guest,ZoneBoxLink link,ZoneBoxLink mount,String peer) throws Exception {
            this.guest=guest;
            receipts=new OperationBook(AREA,guest);
            receipts.connect(mount.control());
            worker.submit(() -> {
                thread=Thread.currentThread();
                session=new CapabilitySession(this,this,link.window(),guest ? peer : "1.20.1",guest ? "1.20.1" : peer,receipts);
            }).get(3,TimeUnit.SECONDS);
        }
        public String instance() { return guest ? "other" : "main"; }
        public ResourceScope manifest() { return AREA; }
        public boolean special() { return guest; }
        public boolean owns(long pos) { return guest==(pos==DEVICE); }
        public long gameTime() { return 4; }
        public BlockBoxAutomation.Proxy proxyAt(long pos) { throw new AssertionError("A direct call materialized a proxy"); }
        public BoxWire.Stock inspect(BoxWire.Stock stock) { throw new AssertionError("A direct call requested a preview"); }
        public boolean wake(Runnable task) { worker.execute(task); return true; }
        public boolean ready() { return thread==Thread.currentThread(); }
        public boolean bound(long position) { return position==DEVICE; }
        public PortGenerations generations() { return generations; }
        public CapabilitySession.Access access(long pos) { return loaded && pos==DEVICE ? this : null; }
        public boolean represents(Resource resource) { return resource.nbt().isEmpty(); }
        public int stackLimit(Resource resource) { return 64; }
        public void nativeScope(boolean entering) {
            check(Thread.currentThread()==thread,"Native scope on socket thread");
            scope+=entering ? 1 : -1;
            check(scope==(entering ? 1 : 0),"Nested or leaking callback");
        }
        public Object provider() { return device; }
        public PortGenerations.Handler handler(Query query) { return new PortGenerations.Handler(handler); }
        public int ports() { descriptions++; return PORTS; }
        public Result invoke(Query query) {
            check(scope==1 && Thread.currentThread()==thread,"Native provider thread");
            calls++;
            switch (query.method()) {
                case SIZE: return Result.number(17);
                case READ: return Result.resource(STONE.withAmount(units));
                case TEST_EXTRACT: case EXTRACT: {
                    if (query.kind()==Kind.ENERGY) return Result.number(Math.min(9,query.amount()));
                    if (query.kind()==Kind.FLUID) return Result.resource(new Resource(Kind.FLUID,"minecraft:water",
                        Math.min(28,query.amount()),""));
                    check(query.slot()==11,"Used sample ordinal instead of native slot");
                    int count=Math.min(units,query.amount());
                    if (query.writes()) units-=count;
                    return count==0 ? Result.ZERO : Result.resource(STONE.withAmount(count));
                }
                case TEST_INSERT: case INSERT: {
                    int count=Math.min(28,query.amount());
                    if (query.writes()) units+=count;
                    return Result.number(count);
                }
                default: throw new AssertionError("Unexpected method");
            }
        }
        void callback(Runnable operation) throws Exception {
            worker.submit(() -> {
                try { operation.run(); }
                finally { session.exit(); }
            }).get(6,TimeUnit.SECONDS);
        }
        public void close() { worker.shutdownNow(); }
    }

    private static void exercise(World a,World b,boolean classic) throws Exception {
        long[] token={0};
        a.callback(() -> {
            var lease=a.session.describe(DEVICE);
            token[0]=lease.provider();
            check(lease.provider()>0 && ((lease.result().value()&(4<<18))!=0)==!classic,"Capability intersection");
            check(a.session.call(DEVICE,token[0],Query.inspect(Method.SIZE,Kind.ITEM,2,0)).value()==17,"First native method");
            for (int i=0;i<12;i++) {
                var result=a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,64,null,false,true));
                check(result.value()==40 && result.resource().equals(STONE.withAmount(40)),"Exact simulation");
            }
            check(a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,64,STONE,true,true)).value()==28,"Destination simulation");
            int prior=b.calls;
            check(a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,-1,11,64,null,false,true)).value()==0
                && a.session.call(DEVICE,token[0]+1,Query.inspect(Method.READ,Kind.ITEM,2,11)).value()==0
                && b.calls==prior,"Unsided authorization or stale generation");
            check(a.session.call(DEVICE,token[0],Query.move(Kind.FLUID,0,0,80,null,false,true)).value()==28,"Fluid result");
            check(a.session.call(DEVICE,token[0],Query.move(Kind.ENERGY,5,0,90,Resource.energy(90),false,true)).value()
                ==(classic ? 0 : 9),"Energy intersection");
        });
        check(b.descriptions==1 && b.units==40 && b.scope==0,"Simulation modified stock or reopened the callback");
        var continuation=new CompletableFuture<Integer>();
        a.callback(() -> {
            var simulation=a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,64,null,false,true));
            check(simulation.value()==40 && b.units==40,"Simulated quantity");
            b.worker.execute(() -> continuation.complete(b.units));
            var actual=a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,20,null,false,false));
            check(actual.value()==20 && actual.resource().equals(STONE.withAmount(20)) && b.units==20,"Actual deduction");
            var put=a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,64,STONE,true,false));
            check(put.value()==28 && b.units==48,"Partial native insertion");
        });
        check(continuation.get(2,TimeUnit.SECONDS)==48,"Native callback was interrupted between calls");
        check(a.receipts.idle() && b.receipts.idle(),"Unacknowledged mutation");
        b.worker.submit(() -> b.handler=new Object()).get();
        a.callback(() -> check(a.session.call(DEVICE,token[0],Query.move(Kind.ITEM,2,11,1,STONE.withAmount(1),false,false))
            .value()==0 && b.units==48,"Stale view reached a replacement handler in the same device"));
        a.callback(() -> {
            long fresh=a.session.describe(DEVICE).provider();
            check(fresh!=token[0] && fresh>0,"Failed to advance provider generation");
            token[0]=fresh;
        });
        b.worker.submit(() -> {
            b.generations.revoke(DEVICE);
            b.device=new Object();
        }).get();
        a.callback(() -> check(a.session.call(DEVICE,token[0],Query.inspect(Method.READ,Kind.ITEM,2,11)).value()==0,
            "Stale handle reached replacement"));
        b.loaded=false;
        a.callback(() -> check(a.session.describe(DEVICE).provider()==0,"Unloaded provider resolved"));
        check(a.session.idle() && b.session.idle(),"Window leaked");
    }

    private static void wire() throws Exception {
        for (var method : Method.values()) {
            var kind=method==Method.CAN_INSERT || method==Method.CAN_EXTRACT ? Kind.ENERGY : Kind.ITEM;
            var query=new Query(method,kind,2,kind==Kind.ITEM ? 11 : 0,method.moves() ? 64 : 0,
                method.moves() || method==Method.VALID || method==Method.STACK_LIMIT ? STONE : null);
            var request=PortCall.create(AREA,false,DEVICE,method==Method.DESCRIBE ? 0 : 1,query);
            byte[] bytes=request.encode();
            check(PortCall.read(bytes).equals(request) && request.addresses(AREA,true) && !request.addresses(AREA,false),
                "Method binding");
            for (int len=0;len<bytes.length;len++) try {
                PortCall.read(Arrays.copyOf(bytes,len));
                throw new AssertionError("Truncated capability request");
            } catch (IOException expected) {}
        }
    }

    public static void main(String[] args) throws Exception {
        wire();
        String previous=System.getProperty("nexus.hubPort");
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort",Integer.toString(socket.getLocalPort()));
        }
        try (var hub=new LoopbackHub("1.20.1",UUID.randomUUID().toString(),(lease,op,data,id) -> {
            throw new AssertionError("No RPC");
        })) {
            for (var peer : new String[]{"1.12.2","1.7.10"}) {
                var guest=new LoopbackHub.Instance("other"+peer,peer,"Other",LoopbackHub.Status.MENU);
                var host=new CompletableFuture<ZoneBoxLink>();
                var control=new CompletableFuture<ZoneBoxLink>();
                hub.mount((lease,link) -> control.complete(link));
                hub.capabilities((lease,link) -> host.complete(link));
                byte[] proof=LoopbackHub.secret();
                LoopbackHub.discover(guest,proof);
                hub.approve(guest.id(),AtomicFiles.objectOf("boxNative","fixture",
                    "scope",ZoneProtocol.scope(AREA.zoneId()),"boxWire",ZoneBoxLink.VERSION));
                var grant=LoopbackHub.discover(guest,proof);
                try (var right=LoopbackHub.openCapabilities(grant);
                     var secondary=LoopbackHub.openMount(grant);
                     var primary=control.get(2,TimeUnit.SECONDS);
                     var left=host.get(2,TimeUnit.SECONDS);
                     var a=new World(false,left,primary,peer); var b=new World(true,right,secondary,peer)) {
                    exercise(a,b,peer.equals("1.7.10"));
                    ActorWindowChecks.exercise(a,b);
                }
                hub.revoke();
            }
        } finally {
            if (previous==null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort",previous);
        }
        System.out.println("PASS first-call typed capabilities, exact slot, face, generation, unload and simulation without stock");
    }
}
