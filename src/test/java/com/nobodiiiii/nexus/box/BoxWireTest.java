package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class BoxWireTest {
    private static final BlockBoxManifest BOX = BoxProjectionTest.manifest(ZoneBounds.blockBox(-8,-64,0,7,31,15));
    private static final Section KEY = new Section(-1,-4,0);

    public static void main(String[] args) throws Exception {
        byte[] sample = null;
        for (int count : List.of(1, 256, 257, 2056, 4095, 4096)) for (boolean uniform : List.of(false, true)) {
            BitSet bits = new BitSet();
            for (int i=0; i<count; i++) bits.set(i * 997 % 4096);
            short[] flags = new short[count];
            for (int i = 0; i < count; i++) flags[i] = (short)(uniform || i%2 == 0 ? 19 : 3);
            var page = new BoxWire.Page(KEY, 17, bits, flags);
            var data = BoxWire.encode(BOX, new BoxWire.Delta(32, List.of(page)));
            var actual = (BoxWire.Delta) BoxWire.decode(BOX, data);
            var restored = actual.pages().get(0);
            check(restored.section().equals(KEY) && restored.cells().equals(bits) && Arrays.equals(restored.values(), flags)
                && restored.revision() == 17 && actual.sequence() == 32, "section round trip");
            if (count == 4096) {
                check(data.length <= (uniform ? 80 : 8270), "dense budget");
                if (!uniform) sample = data;
                System.out.println("dense uniform=" + uniform + " bytes=" + data.length);
            }
            reject(Arrays.copyOf(data, data.length-1));
            reject(Arrays.copyOf(data, data.length+1));
            if (count == 4096 && !uniform) {
                byte[] corrupt = data.clone();
                corrupt[corrupt.length - 2] = 127;
                reject(corrupt);
            }
        }
        var source = new Endpoint("host", -8, -64, 1);
        var target = new Endpoint("guest", -8, -64, 1);
        itemViews(source,target);
        var transfer = new Transfer(UUID.randomUUID(), BOX.zoneId(), BOX.geometryRevision(), BOX.scopeEpoch(), source, target,
            new Resource(Kind.ITEM, "minecraft:diamond", 32, "{\"x\":\"" + "中文数据".repeat(4094) + "\"}"));
        var proof = new Receipt(transfer, ReceiptState.DEBITED);
        UUID id = UUID.randomUUID();
        for (var message : List.of(new BoxWire.Hello(Map.of(KEY,new BoxWire.Digest(-1,2))),
            new BoxWire.State(0,false,true), BoxWire.Traffic.EMPTY,
            new BoxWire.Traffic(List.of(transfer),Set.of(id)),
            new BoxWire.Traffic(List.of(new Transfer(id, BOX.zoneId(), BOX.geometryRevision(), BOX.scopeEpoch(),
                source, target, transfer.resource(), 4, true)), Set.of()),
            new BoxWire.Stock(1, -1, Kind.ITEM, -1, false, false, List.of()),
            new BoxWire.Stock(1, -1, Kind.ITEM, 5, true, true, List.of(transfer.resource())),
            new BoxWire.Request(id, target, transfer, Next.CREDIT_TARGET, proof),
            new BoxWire.Request(id, source, transfer, Next.SETTLE_SOURCE, new Receipt(transfer, ReceiptState.CREDITED, 17)),
            new BoxWire.Response(id, Observation.confirmed(new Receipt(transfer, ReceiptState.DEBITED, 21))),
            new BoxWire.Stock(2, 0, Kind.ITEM, 1, true, true, List.of(transfer.resource().withAmount(4096))),
            new BoxWire.Request(id, target, transfer, null, null),
            new BoxWire.Finished(id, target),
            new BoxWire.Response(id, Observation.absent()),
            new BoxWire.Response(id, Observation.confirmed(proof)), new BoxWire.Response(id,Observation.unavailable()))) {
            check(BoxWire.decode(BOX, BoxWire.encode(BOX,message)).equals(message), "control message round trip");
        }
        var query = BoxWire.encode(BOX, new BoxWire.Stock(1, 0, Kind.ITEM, 1, false, false, List.of()));
        for (int offset : new int[]{1, 2, 3, 4}) {
            var invalid = query.clone();
            invalid[query.length - offset] = 9;
            reject(invalid);
        }
        var placed = BOX.single(com.nobodiiiii.nexus.zone.ZoneCells.pack(10, 60, 1), true);
        long retainedAt = placed.bounds().cells().positions()[0];
        var held = new BoxWire.State(42, true, true, Set.of(retainedAt));
        var receipt = BoxWire.encode(placed, held);
        check(held.equals(BoxWire.decode(placed, receipt)) && BoxWire.decode(BOX, receipt) == null,
            "custody is scoped to the installed layout");
        var invalidPosition = receipt.clone();
        invalidPosition[invalidPosition.length - 1] ^= 1;
        reject(placed, invalidPosition);
        reject(placed, Arrays.copyOf(receipt, receipt.length - 1));
        var extra = placed.single(com.nobodiiiii.nexus.zone.ZoneCells.pack(11, 60, 1), true);
        var duplicate = BoxWire.encode(extra, new BoxWire.State(42, true, true,
            Set.of(retainedAt, extra.bounds().cells().positions()[1])));
        System.arraycopy(duplicate, duplicate.length - 16, duplicate, duplicate.length - 8, 8);
        reject(extra, duplicate);
        var job = new BoxWire.Request(id, target, transfer, Next.CREDIT_TARGET, proof);
        check(BoxWire.decode(placed, BoxWire.encode(placed, job)).equals(job)
                && BoxWire.decode(placed, BoxWire.encode(BOX, job)) == null,
            "retained ledger identity and fresh projection generation");
        var edit = new BoxWire.CellDelta(BOX.layoutRevision(), placed.layoutRevision(), 12,
            BOX.bounds().cells().changesTo(placed.bounds().cells()));
        var marker = BoxWire.encode(placed, edit);
        check(marker.length < 80 && edit.equals(BoxWire.decode(BOX, marker)) && edit.equals(BoxWire.decode(placed, marker)),
            "one cell marker can arrive on either side of the durable receipt");
        reject(Arrays.copyOf(marker, marker.length - 1));
        var malformed = marker.clone();
        malformed[malformed.length - 1] = 2;
        reject(malformed);
        var other = BOX.edit(ZoneBounds.blockBox(18,0,0,19,0,1),true);
        check(BoxWire.decode(other, marker) == null, "cell markers cannot cross a regional edit");
        check(BoxWire.decode(other,sample)==null,"retired revision ignored");
        var wrong = sample.clone();
        wrong[5] ^= 1;
        reject(wrong);
        reject(new byte[ZoneBoxLink.MAX_PACKET + 1]);
        relay(sample);
        System.out.println("PASS bounded box wire, validation and authenticated bidirectional stream revocation");
    }

    private static void itemViews(Endpoint source, Endpoint target) throws Exception {
        var unit=new PortableItem(new ItemIdentity("fixture:part","{tag:{Damage:3,grade:4b}}"),
            1,null,"1.20.1-"+"a".repeat(64),16);
        var batch=Resource.item(unit,4096);
        var split=Resource.item(unit.withView("1.18.2-"+"b".repeat(64),16),5);
        var changed=new Resource(Kind.ITEM,"fixture:part",5,"{tag:{grade:4b,Damage:4}}");
        var query=PortCall.Query.move(Kind.ITEM,1,0,4096,batch,false,false);
        check(query.matches(split) && !query.matches(changed) && !batch.equals(split.withAmount(4096)),
            "Match by unit, keep exact request for receipts");
        var call=PortCall.create(BOX,false,0,1,query);
        check(PortCall.read(call.encode()).equals(call),"Item view lost on native request");
        var reply=new PortCall.Reply(1,PortCall.Result.resource(split).validate(query));
        check(PortCall.Reply.read(reply.encode()).equals(reply),"Item view lost on partial response");
        var stock=new ArrayList<Resource>();
        for (var resource : List.of(batch,split,changed)) BoxWire.Stock.addItem(stock,resource);
        check(stock.equals(List.of(batch.withAmount(4101),changed)),"Stock merged different identities or split on icon");
        var tx=new Transfer(UUID.randomUUID(),BOX.zoneId(),BOX.geometryRevision(),BOX.scopeEpoch(),source,target,batch);
        var buffer=BoundaryBufferState.proxy(source).insertItem(0,batch).state().debit(tx).state();
        var loaded=BoundaryBufferState.read(buffer.json());
        check(TransferActions.outgoing(loaded,Kind.ITEM)==null && loaded.debit(tx).receipt().transfer().equals(tx),
            "Reload changed the reservation or receipt");
        var released=loaded.finish(new Receipt(tx,ReceiptState.CREDITED,10)).state();
        check(released.extractItem(0,changed).amount()==0,"Different damage consumed stock");
        var rest=released.extractItem(0,split).state();
        check(TransferActions.outgoing(rest,Kind.ITEM).equals(batch.withAmount(4081)),
            "Partial settlement or extraction replaced stored view or truncated count");
    }

    private static void relay(byte[] sample) throws Exception {
        String old = System.getProperty("nexus.hubPort");
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort", Integer.toString(socket.getLocalPort()));
        }
        String session = UUID.randomUUID().toString();
        try (var hub = new LoopbackHub("1.20.1",session,(lease, op, data, id)->{throw new AssertionError("JSON RPC");})) {
            var peer = new LoopbackHub.Instance("guest","1.18.2","Fixture",LoopbackHub.Status.MENU);
            var accepted = new CompletableFuture<ZoneBoxLink>();
            hub.box((lease,link)->accepted.complete(link));
            var proof = LoopbackHub.secret();
            LoopbackHub.discover(peer,proof);
            hub.approve(peer.id(), AtomicFiles.objectOf("boxNative","fixture","boxWire", ZoneBoxLink.VERSION,
                "scope",ZoneProtocol.scope(BOX.zoneId())));
            var lease = LoopbackHub.discover(peer,proof);
            try {
                LoopbackHub.openBox(new LoopbackHub.Lease(peer.id(),session, LoopbackHub.secret(),lease.settings(),lease.peer())).close();
                throw new AssertionError("Unapproved lease opened a projection");
            } catch (IOException rejected) { check(!accepted.isDone(), "no unauthenticated link"); }
            try (var guest = LoopbackHub.openBox(lease); var host = accepted.get(2, TimeUnit.SECONDS)) {
                check(host.scope().equals(guest.scope()) && host.scope().equals(ZoneProtocol.scope(BOX.zoneId())), "box scope");
                check(guest.send(sample) && Arrays.equals(sample,await(host)), "guest to host");
                byte[] ack = BoxWire.encode(BOX,new BoxWire.State(1,true,true));
                check(host.send(ack) && Arrays.equals(ack,await(guest)), "host to guest");
                hub.revoke();
                long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                while ((host.open() || guest.open()) && System.nanoTime()<end) Thread.sleep(1);
                check(!host.open() && !guest.open() && !guest.send(sample) && !host.send(ack), "revoked stream");
            }
        } finally {
            if (old == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort",old);
        }
    }

    private static byte[] await(ZoneBoxLink link) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime()<end) {
            var value=link.poll();
            if (value!=null) return value;
            Thread.sleep(1);
        }
        throw new AssertionError("box wire timeout");
    }
    private static void reject(byte[] bytes) throws Exception {
        reject(BOX, bytes);
    }
    private static void reject(BlockBoxManifest box, byte[] bytes) throws Exception {
        try { BoxWire.decode(box,bytes); throw new AssertionError("invalid packet accepted"); }
        catch (IOException expected) {}
    }
    private static void check(boolean value,String message) { if (!value) throw new AssertionError(message); }
}
