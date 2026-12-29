package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** World-scoped resource exchange. Discovery is cheap and independent of the custody ledger.
 * Exactly one native server resolves a handler and acts on it, always on its own tick thread. */
public final class WorldResources implements AutoCloseable {
    public interface Host extends BlockBoxAutomation.Site {
        BoxWire.Stock inspect(BoxWire.Stock request);
        default ResourceScope portScope() { return manifest(); }
    }

    private final Host host;
    private final Supplier<Count> gate;
    private final BooleanSupplier settle;
    private final BlockBoxCapabilityLink link;
    private final CompletableFuture<BlockBoxCapabilityBridge> ledger;
    private final BlockBoxAutomation automation;
    private final ArrayDeque<BoxWire.Stock> pending = new ArrayDeque<>();
    private volatile Predicate<BoxWire.Message> sender;
    private CapabilitySession direct;
    private final OperationBook receipts;
    private BoxWire.Traffic incoming = BoxWire.Traffic.EMPTY, sent;

    /** A column projection has no local custody page. The codec and this endpoint both
     * reject transfers, even if a caller supplies a writable stock reply. */
    public WorldResources(Host host, BooleanSupplier live) {
        receipts=null;
        this.host = host;
        this.gate = () -> live.getAsBoolean() ? null : Count.BLOCK_SESSION_OFFLINE;
        settle = () -> false;
        link = null;
        ledger = null;
        automation = new BlockBoxAutomation(host);
    }

    public WorldResources(Host host, BooleanSupplier live, BooleanSupplier settle,
                          Function<Endpoint, BlockBoxCapabilityBridge.Port> factory, Executor io, Path path, boolean automatic) {
        this(host,() -> live.getAsBoolean() ? null : Count.BLOCK_SESSION_OFFLINE,settle,factory,io,path,automatic);
    }

    WorldResources(Host host, Supplier<Count> gate, BooleanSupplier settle,
                   Function<Endpoint, BlockBoxCapabilityBridge.Port> factory, Executor io, Path path, boolean automatic) {
        this.host = host;
        this.gate = gate;
        this.settle = settle;
        var basis = host.manifest();
        receipts=new OperationBook(host.portScope(),host.special());
        // A port is a cheap coordinate wrapper, never keep a mod handler or a world-wide map of visited addresses.
        link = new BlockBoxCapabilityLink(basis, host.special(), factory);
        ledger = host.special() ? null : CompletableFuture.supplyAsync(() -> {
            try { return new BlockBoxCapabilityBridge(path,basis,link::port); }
            catch (IOException failed) { throw new CompletionException(failed); }
        },io);
        automation = automatic ? new BlockBoxAutomation(host) : null;
    }

    private BlockBoxCapabilityBridge current() {
        return ledger != null && ledger.isDone() && !ledger.isCompletedExceptionally() ? ledger.join() : null;
    }

    public long servingWindow() { return direct==null ? 0 : direct.servingWindow(); }
    public boolean continuing() { return direct!=null && direct.continuing(); }
    public boolean available() { return sender != null && (continuing() || gate.get()==null); }
    public boolean transfers() { return link != null && automation != null && available(); }
    public Count discoveryDenial() {
        if (automation==null || sender==null) return Count.BLOCK_SESSION_OFFLINE;
        return continuing() ? null : gate.get();
    }
    public boolean discovery() { return discoveryDenial()==null; }

    public CapabilitySession bind(CapabilitySession.Host owner,com.nobodiiiii.nexus.runtime.DirectionWindow window,
                                  String local,String peer) {
        if (!discovery()) throw new IllegalStateException("Inactive resource session");
        return direct=new CapabilitySession(owner,host,window,local,peer,receipts);
    }
    public void control(com.nobodiiiii.nexus.runtime.MountChannel channel) {
        if (receipts!=null) receipts.connect(channel);
    }
    void watch(LiveMount mount) throws IOException { mount.bind(receipts); }
    public String pendingOperation() { return receipts==null ? null : receipts.issue(); }
    public void unbind(CapabilitySession session) { if (direct==session) direct=null; }

    public boolean idle() {
        var active = current();
        return (direct==null || direct.idle()) && (receipts==null || receipts.idle())
            && (ledger == null || active != null && active.idle());
    }

    public CompletableFuture<Entry> submit(Transfer tx) {
        if (ledger == null || gate.get()!=null) return CompletableFuture.failedFuture(new IllegalStateException("主端转运账本未就绪"));
        return ledger.thenCompose(bridge -> bridge.submit(tx));
    }

    public void connect(Predicate<BoxWire.Message> send) {
        pending.clear();
        incoming = BoxWire.Traffic.EMPTY;
        sent = null;
        if (automation != null) automation.queries.clear();
        sender = send;
        if (link != null) link.connect(send);
    }

    public boolean owns(long pos) { return host.owns(pos); }
    public boolean movingCells() {
        return host.manifest() instanceof BlockBoxManifest manifest && !manifest.spaces().isEmpty();
    }

    public void bindingsChanged() {
        if (receipts!=null) receipts.geometry(host.portScope());
    }

    public void geometry(boolean regional) {
        pending.clear();
        incoming = BoxWire.Traffic.EMPTY;
        sent = null;
        var next = host.manifest();
        bindingsChanged();
        if (link != null) link.geometry(next);
        if (ledger != null) ledger.thenAccept(bridge -> bridge.geometry(next));
        if (automation != null) automation.geometry(regional);
    }

    public void changed(long pos) {
        if (link != null && automation != null) automation.changed(pos);
    }
    public void forget(long pos) {
        if (automation != null) automation.queries.forget(pos);
    }

    public BoxWire.Stock stock(long pos, Kind kind, int face) {
        return automation != null && available() && kind != null && face >= -1 && face <= 5
            ? automation.read(pos,kind,face) : null;
    }

    public void pull(long pos, int face, Resource sample) {
        if (transfers()) automation.pull(pos,face,sample);
    }

    public void receive(BoxWire.Message message) {
        if (message instanceof BoxWire.Stock stock) {
            receiveStock(stock);
        } else if (message instanceof BoxWire.Stocks batch) {
            for (var stock : batch.values()) receiveStock(stock);
        } else if (link == null) {
            throw new IllegalArgumentException("Read-only resource session");
        } else if (message instanceof BoxWire.Traffic traffic) {
            if (automation == null) return;
            for (var job : traffic.transfers()) {
                var source = job.source();
                if (!Features.port(job.resource().kind())) throw new IllegalArgumentException("Disabled capability transfer");
                if (!host.owns(ZoneCells.pack(source.x(),source.y(),source.z()))
                        || job.returning() && !job.target().instanceId().equals(host.instance()))
                    throw new IllegalArgumentException("Invalid automatic transfer direction");
            }
            incoming = traffic;
        } else if (settle.getAsBoolean()) link.receive(message);
    }

    private void receiveStock(BoxWire.Stock stock) {
        if (automation == null || !Features.port(stock.kind()) || !available()) return;
        if (host.owns(stock.position()) == stock.reply()) throw new IllegalArgumentException("Invalid capability query owner");
        if (stock.reply()) automation.queries.receive(readable(stock),host.gameTime());
        else if (pending.size() < 2 * BoxWire.Stocks.MAX) pending.addLast(stock);
    }

    private BoxWire.Stock readable(BoxWire.Stock value) {
        return link == null && value.writable() ? new BoxWire.Stock(value.id(),value.position(),value.kind(),
            value.face(),true,false,value.samples()) : value;
    }

    private void answer(Predicate<BoxWire.Message> send) {
        if (pending.isEmpty()) return;
        var replies = new ArrayList<BoxWire.Stock>();
        long deadline = System.nanoTime() + 1_000_000L;
        // At most four resources of 16 Ki UTF-16 characters each fit in one stock reply.
        // Leave enough space for one worst-case reply and the wire envelope.
        int budget = 256 * 1024;
        do {
            var request = pending.removeFirst();
            if (!host.owns(request.position())) continue;
            BoxWire.Stock reply;
            try { reply = host.inspect(request); }
            catch (RuntimeException | LinkageError unavailable) { reply = null; }
            if (reply == null) reply = new BoxWire.Stock(request.id(),request.position(),request.kind(),
                request.face(),true,false,List.of());
            replies.add(readable(reply));
            for (var value : reply.samples()) budget -= 40 + 3 * (value.id().length()+value.nbt().length())
                + (value.item()==null ? 0 : value.item().icon().length());
        } while (!pending.isEmpty() && replies.size() < BoxWire.Stocks.MAX && budget > 0 && System.nanoTime() < deadline);
        if (!replies.isEmpty()) send.test(new BoxWire.Stocks(replies));
    }

    public void settle() {
        if (receipts!=null) receipts.settle();
        var jobs = current();
        if (jobs != null && !jobs.idle() && settle.getAsBoolean()) jobs.tick(host.gameTime(),gate.get()!=null);
    }

    public void tick() {
        // The shared direction window and recovery of prior receipts remain active.
        if (!Features.PORTS) return;
        var send = sender;
        if (send == null || automation == null || gate.get()!=null) { pending.clear(); return; }
        if (link != null) {
            var traffic = automation.tick(incoming,current());
            if (!traffic.equals(sent) && send.test(traffic)) sent = traffic;
        }
        answer(send);
        automation.queries.send(host.gameTime(),send::test);
    }

    @Override public void close() {
        control(null);
        connect(null);
        if (link != null) link.close();
        if (ledger != null) ledger.thenCompose(BlockBoxCapabilityBridge::closeAsync).join();
    }
}
