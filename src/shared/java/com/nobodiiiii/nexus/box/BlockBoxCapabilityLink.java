package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.BlockBoxCapabilityBridge.Port;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

/** Lost replies are reconciled against the native endpoint's in-memory receipt. */
public final class BlockBoxCapabilityLink implements AutoCloseable {
    private static final int LIMIT = 16;
    private record Pending(Transfer transfer, CompletableFuture<Observation> result) {}
    private final boolean special;
    private final Function<Endpoint, Port> local;
    private final ConcurrentHashMap<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicInteger executing = new AtomicInteger();
    private volatile ResourceScope manifest;
    private volatile Predicate<BoxWire.Message> sender;

    public BlockBoxCapabilityLink(ResourceScope manifest, boolean special, Function<Endpoint, Port> local) {
        this.manifest = manifest;
        this.special = special;
        this.local = local;
    }

    public synchronized void geometry(ResourceScope next) {
        if (manifest.geometryRevision() != next.geometryRevision()) connect(null);
        else for (var call : pending.values()) {
            try { call.transfer.validateFor(next); }
            catch (IllegalArgumentException retired) { call.result.complete(Observation.unavailable()); }
        }
        manifest = next;
    }

    public synchronized void connect(Predicate<BoxWire.Message> send) {
        sender = send;
        pending.values().forEach(p -> p.result.complete(Observation.unavailable()));
        pending.clear();
    }

    public Port port(Endpoint endpoint) {
        if (local(endpoint)) return local.apply(endpoint);
        return new Port() {
            @Override public CompletableFuture<Observation> observe(Transfer transfer) {
                return request(endpoint, transfer, null, null);
            }
            @Override public CompletableFuture<Receipt> execute(Transfer transfer, Next action, Receipt proof) {
                return request(endpoint, transfer, action, proof).thenApply(Observation::receipt);
            }
            @Override public void completed(UUID id) {
                var send = sender;
                if (send != null) send.test(new BoxWire.Finished(id, endpoint));
            }
        };
    }

    private synchronized CompletableFuture<Observation> request(Endpoint endpoint, Transfer transfer, Next action, Receipt proof) {
        var send = sender;
        if (send == null || special || pending.size() >= LIMIT)
            return CompletableFuture.completedFuture(Observation.unavailable());
        UUID id = UUID.randomUUID();
        var result = new CompletableFuture<Observation>();
        var call = new Pending(transfer, result);
        pending.put(id, call);
        result.completeOnTimeout(Observation.unavailable(), 700, TimeUnit.MILLISECONDS)
            .whenComplete((ignored, failure) -> pending.remove(id, call));
        try {
            transfer.validateFor(manifest);
            if (send != sender || !send.test(new BoxWire.Request(id, endpoint, transfer, action, proof)))
                result.complete(Observation.unavailable());
        } catch (RuntimeException failed) {
            result.completeExceptionally(failed);
        }
        return result;
    }

    public void receive(BoxWire.Message message) {
        var send = sender;
        if (send == null) return;
        if (special && message instanceof BoxWire.Finished finished) {
            var at = finished.endpoint();
            if (!local(at))
                throw new IllegalArgumentException("Invalid completion endpoint");
            var port = local.apply(at);
            if (port != null) port.completed(finished.id());
            return;
        }
        if (!special && message instanceof BoxWire.Response response) {
            var call = pending.get(response.id());
            if (call == null) return;
            var receipt = response.result().receipt();
            if (receipt != null && !call.transfer.equals(receipt.transfer()))
                throw new IllegalArgumentException("Mismatched transfer receipt");
            call.result.complete(response.result());
            return;
        }
        if (!special || !(message instanceof BoxWire.Request req) || !local(req.endpoint()))
            throw new IllegalArgumentException("Invalid boundary request direction");
        req.transfer().validateFor(manifest);
        // Old ledger entries can still settle a prior debit. A fresh debit cannot start.
        if (req.action()==Next.DEBIT_SOURCE && !Features.port(req.transfer().resource().kind()))
            throw new IllegalArgumentException("Disabled capability transfer");
        var port = local.apply(req.endpoint());
        if (port == null || executing.get() >= LIMIT) {
            send.test(new BoxWire.Response(req.id(), Observation.unavailable()));
            return;
        }
        executing.incrementAndGet();
        CompletableFuture<Observation> response;
        try {
            response = req.action() == null ? port.observe(req.transfer())
                : port.execute(req.transfer(), req.action(), req.proof()).thenApply(value ->
                    value == null ? Observation.absent() : Observation.confirmed(value));
        } catch (RuntimeException failed) {
            response = CompletableFuture.failedFuture(failed);
        }
        response.copy().completeOnTimeout(Observation.unavailable(), 400, TimeUnit.MILLISECONDS).whenComplete((result, failure) -> {
            executing.decrementAndGet();
            if (sender == send) send.test(new BoxWire.Response(req.id(), failure == null ? result : Observation.unavailable()));
        });
    }

    private boolean local(Endpoint endpoint) {
        return endpoint.instanceId().equals(special ? manifest.targetInstanceId() : manifest.mainInstanceId());
    }

    @Override public void close() { connect(null); }
}
