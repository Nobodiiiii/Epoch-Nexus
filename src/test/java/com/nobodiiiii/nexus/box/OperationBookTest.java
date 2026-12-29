package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall.*;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class OperationBookTest {
    private static final long POS=ZoneCells.pack(2,60,1);
    private static final Resource STONE=new Resource(Kind.ITEM,"minecraft:stone",40,"");
    private static final BlockBoxManifest AREA=new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(2,60,1,2,60,1),
        "host","guest","1.20.1",BlockBoxManifest.State.ACTIVE,1,1);

    private static PortCall take(long provider) {
        return PortCall.create(AREA,false,POS,provider,Query.move(Kind.ITEM,3,0,40,STONE,false,false));
    }
    private static void check(boolean yes,String why) { if (!yes) throw new AssertionError(why); }

    private static Reply moved(int quantity) { return new Reply(1,Result.resource(STONE.withAmount(quantity))); }

    private static void cancelRace() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var wins=new AtomicInteger();
            for (int i=0;i<500;i++) {
                var book=new OperationBook(AREA,true);
                PortCall call=take(1);
                check(book.reserve(call),"Missing reservation");
                var gate=new CyclicBarrier(2);
                var performed=pool.submit(() -> {
                    gate.await();
                    return book.execute(call,() -> { wins.incrementAndGet(); return moved(20); });
                });
                var cancelled=pool.submit(() -> { gate.await(); return book.cancelOrResult(call); });
                var result=performed.get(2,TimeUnit.SECONDS);
                var observed=cancelled.get(2,TimeUnit.SECONDS);
                check(observed==null || result.equals(observed),"Cancelled a started operation");
                check(book.execute(call,() -> { throw new AssertionError("Replayed mutation"); }).equals(result),"Lost first outcome");
            }
            System.out.println("PASS 500 cancellation/start races with "+wins+" executions");
        } finally { pool.shutdownNow(); }
    }

    private static void failure() throws Exception {
        var book=new OperationBook(AREA,true);
        var call=take(1);
        check(book.reserve(call),"Failure reservation");
        var count=new AtomicInteger(100);
        try {
            book.execute(call,() -> {
                count.addAndGet(-5);
                throw new IllegalStateException("Unobservable private effect");
            });
            throw new AssertionError("Unknown outcome became refusal");
        } catch (DirectionWindow.Unresolved expected) {}
        check(count.get()==95 && book.fenced() && !book.idle() && !book.reserve(take(2))
            && book.cancelOrResult(call)==null && book.issue().contains(call.operation().toString()),"Unresolved operation reopened");
        try {
            book.execute(call,() -> { throw new AssertionError("Retried after throw"); });
            throw new AssertionError("Unconfirmed execution replayed");
        } catch (IOException expected) {}
    }

    private static void measurableException() {
        var inventory=new CapabilitySession.Access() {
            int units=100;
            public Object provider() { return this; }
            public int ports() { return 1<<12; }
            public Result invoke(Query query) {
                if (query.method()==Method.READ) return Result.resource(STONE.withAmount(units));
                if (query.method()==Method.EXTRACT) {
                    units-=20;
                    throw new IllegalStateException("Partial debit");
                }
                throw new AssertionError("No compensation");
            }
        };
        var result=ObservedTransfer.run(inventory,take(1).query());
        check(result.value()==20 && result.resource().amount()==20 && inventory.units==80,"Observable partial effect lost");
    }

    private static void custody() {
        var origin=new BoundaryTransferLedger.Endpoint("other",2,60,1);
        var receiver=new BoundaryTransferLedger.Endpoint("host",2,60,1);
        var offer=new BoundaryTransferLedger.Transfer(UUID.randomUUID(),AREA.zoneId(),1,1,origin,receiver,STONE,3,false);
        var custody=BoundaryBufferState.proxy(origin).insert(STONE).state();
        var debit=custody.debit(offer);
        var partial=new BoundaryTransferLedger.Receipt(offer,BoundaryTransferLedger.ReceiptState.CREDITED,28);
        var retained=debit.state().finish(partial).state();
        check(retained.finish(partial).state()==retained,"Duplicate credit changed the balance");
        var page=new PortStorage();
        page.update(new PortStorage.Balance(AREA.zoneId(),1<<12,retained.reservationsOnly(),
            BoundaryBufferState.proxy(origin),new int[]{5,0,0,0,0,0},new long[3]));
        var reopened=PortStorage.read(page.snapshot(),0,0);
        long held=reopened.get(POS).outgoing().items().get(0).amount();
        check(held==12 && 60+partial.amount()+held==100,"Output-only remainder was lost or refunded twice");
        System.out.println("PASS 60 source + 28 accepted + 12 in single native custody after reread");
    }

    private static void delivery() throws Exception {
        String previous=System.getProperty("nexus.hubPort");
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort",Integer.toString(socket.getLocalPort()));
        }
        try (var hub=new LoopbackHub("1.18.2",UUID.randomUUID().toString(),(lease,op,data,id) -> {
            throw new AssertionError("No general RPC");
        })) {
            var guest=new LoopbackHub.Instance("guest","1.20.1","Other",LoopbackHub.Status.MENU);
            var connections=new LinkedBlockingQueue<ZoneBoxLink>();
            hub.mount((lease,link) -> connections.add(link));
            byte[] proof=LoopbackHub.secret();
            LoopbackHub.discover(guest,proof);
            hub.approve(guest.id(),AtomicFiles.objectOf("boxNative","fixture","scope",ZoneProtocol.scope(AREA.zoneId()),
                "boxWire",ZoneBoxLink.VERSION));
            var owner=new OperationBook(AREA,true);
            var client=new OperationBook(AREA,false);
            var inventory=new AtomicInteger(100);
            var call=take(1);
            var grant=LoopbackHub.discover(guest,proof);
            try (var right=LoopbackHub.openMount(grant); var left=connections.poll(2,TimeUnit.SECONDS)) {
                owner.connect(right.control());
                client.connect(left.control());
                var reply=client.submit(call,() -> {
                    try {
                        owner.execute(call,() -> {
                            check(!owner.idle() && !client.idle(),"Save allowed in-flight mutation");
                            inventory.addAndGet(-40);
                            return moved(40);
                        });
                        return null; // Primary result dropped after the owner recorded its debit.
                    } catch (IOException failure) { throw new AssertionError(failure); }
                });
                check(moved(40).equals(reply) && inventory.get()==60 && client.idle() && owner.idle(),"Lost result not reconciled");
                check(client.submit(call,() -> {throw new AssertionError("Second delivery");}).equals(Reply.DENIED),
                    "Caller received duplicate resource");
                check(owner.execute(call,() -> {throw new AssertionError("Executed after replacement");}).equals(moved(40)),
                    "Cannot recover original receipt after replacement");
                var cancelled=take(2);
                check(client.submit(cancelled,() -> null).equals(Reply.DENIED)
                    && owner.execute(cancelled,() -> {throw new AssertionError("Late execution");}).equals(Reply.DENIED),
                    "Execute after confirmed cancellation");
                for (int i=0;i<300;i++) {
                    var another=take(1);
                    check(client.submit(another,() -> null).equals(Reply.DENIED),"Missing cancellation");
                }
                check(!owner.reserve(cancelled) && client.submit(cancelled,() -> {
                    throw new AssertionError("Reissued retired ID");
                }).equals(Reply.DENIED),"A retired ID reopened after receipt eviction");
            }
            try {
                owner.execute(call,() -> {throw new AssertionError("Duplicate after replacement");});
                throw new AssertionError("Retired record accepted as a new operation");
            } catch (IOException expected) {}
            var alias=new PortCall(call.zone(),call.space(),call.caller(),call.owner(),call.epoch(),call.layout(),call.position(),
                2,call.operation(),call.query());
            try {
                check(!owner.reserve(alias),"Same ID authorized a replacement machine");
            } catch (IOException expected) {}
            check(inventory.get()==60 && client.idle() && owner.idle(),"Unsettled receipt");
            var missing=take(1);
            var ran=new CountDownLatch(1);
            var machine=Executors.newSingleThreadExecutor();
            try (var old=LoopbackHub.openMount(grant); var sender=connections.poll(2,TimeUnit.SECONDS)) {
                owner.connect(old.control());
                client.connect(sender.control());
                var delivery=machine.submit(() -> client.submit(missing,() -> {
                    try {
                        owner.execute(missing,() -> {
                            inventory.addAndGet(-20);
                            return moved(20);
                        });
                        old.close();
                        sender.close();
                        ran.countDown();
                        return null;
                    } catch (IOException failed) { throw new AssertionError(failed); }
                }));
                check(ran.await(2,TimeUnit.SECONDS) && !client.idle() && !owner.idle(),"Disconnected record disappeared");
                try (var renewed=LoopbackHub.openMount(grant); var caller=connections.poll(2,TimeUnit.SECONDS)) {
                    owner.connect(renewed.control());
                    client.connect(caller.control());
                    check(delivery.get(3,TimeUnit.SECONDS).equals(moved(20)) && inventory.get()==40,
                        "Lost debit after control channel renewal");
                    check(owner.idle() && client.idle() && !owner.fenced() && !client.fenced(),"Rejoin did not settle");
                }
            } finally { machine.shutdownNow(); }
        } finally {
            if (previous==null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort",previous);
        }
        System.out.println("PASS lost receipt, cancellation, exactly-once delivery and provider replacement");
    }

    public static void main(String[] args) throws Exception {
        cancelRace();
        failure();
        measurableException();
        custody();
        delivery();
    }
}
