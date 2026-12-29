package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Next;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Observation;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Receipt;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.ReceiptState;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Consumer;

/** Coordinates independent transfers without waiting for network I/O or forcing either world to save. */
public final class BlockBoxCapabilityBridge implements AutoCloseable {
    public interface Port {
        CompletableFuture<Observation> observe(Transfer transfer);
        CompletableFuture<Receipt> execute(Transfer transfer, Next action, Receipt proof);
        default void completed(UUID id) {}
    }

    private volatile ResourceScope manifest;
    public void geometry(ResourceScope next) { manifest = next; }
    private final Function<Endpoint, Port> ports;
    private final BoundaryTransferLedger ledger;
    private final ExecutorService worker;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicInteger submissions = new AtomicInteger();
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();
    private final Set<UUID> fresh = new HashSet<>();
    private final Set<UUID> inFlight = new HashSet<>();
    private final Map<UUID, CompletableFuture<BoundaryTransferLedger.Entry>> watchers = new HashMap<>();
    private volatile boolean recovery;
    private volatile Throwable failure;
    private volatile boolean closed, pending;

    /** Open on a worker before binding to the server tick. */
    public BlockBoxCapabilityBridge(Path ledgerPath, ResourceScope manifest, Function<Endpoint, Port> ports) throws IOException {
        this.manifest = manifest;
        this.ports = ports;
        ledger = BoundaryTransferLedger.open(ledgerPath);
        pending = ledger.hasPending();
        worker = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "Epoch Nexus box settlement");
            thread.setDaemon(true);
            return thread;
        });
    }

    public CompletableFuture<BoundaryTransferLedger.Entry> submit(Transfer transfer) {
        return submit(transfer, false);
    }

    CompletableFuture<BoundaryTransferLedger.Entry> watch(Transfer transfer) {
        return submit(transfer, true);
    }

    private synchronized CompletableFuture<BoundaryTransferLedger.Entry> submit(Transfer transfer, boolean watch) {
        transfer.validateFor(manifest);
        if (!Features.port(transfer.resource().kind()))
            return CompletableFuture.failedFuture(new IllegalStateException("该类跨版本资源转运已关闭"));
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("方块盒转运账本已关闭"));
        submissions.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            try {
                boolean newTransfer = ledger.entry(transfer.txId()) == null;
                var entry = ledger.begin(transfer);
                if (newTransfer) fresh.add(transfer.txId());
                if (watch && !entry.complete()) return watchers.computeIfAbsent(transfer.txId(), ignored -> new CompletableFuture<>());
                return CompletableFuture.completedFuture(entry);
            } catch (IOException failed) {
                throw new CompletionException(failed);
            } finally {
                pending = ledger.hasPending();
                submissions.decrementAndGet();
            }
        }, worker).thenCompose(result -> result);
    }

    public void tick(long gameTime) { tick(gameTime, false); }

    public synchronized void tick(long gameTime, boolean recoveryOnly) {
        recovery = recoveryOnly;
        if (closed || failure != null || !pending || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                if (recoveryOnly) fresh.clear();
                for (UUID id : ledger.work(BoxWire.JOBS - inFlight.size())) {
                    if (inFlight.size() >= BoxWire.JOBS) break;
                    if (!inFlight.add(id)) continue;
                    var tx = ledger.entry(id).transfer();
                    var source = ports.apply(tx.source());
                    var target = ports.apply(tx.target());
                    var debit = observe(source, tx);
                    var credit = observe(target, tx);
                    resume(debit.thenCombine(credit, Evidence::new),
                        evidence -> advance(tx, source, target, evidence));
                }
            } catch (RuntimeException failed) {
                failure = failed;
            } finally {
                running.set(false);
            }
        });
    }

    private record Evidence(Observation source, Observation target) {}

    // Exactly one continuation per txId may touch the ledger. A confirmed action supplies
    // the next observation directly. Re-read both sides only after a lost or stale reply.
    private void advance(Transfer tx, Port source, Port target, Evidence evidence) {
        var id = tx.txId();
        var debit = evidence.source();
        var credit = evidence.target();
        if (recovery || !debit.reachable() || !credit.reachable()) fresh.remove(id);
        Next action;
        try {
            action = fresh.contains(id) ? ledger.advance(id, debit, credit) : ledger.recover(id, debit, credit);
        } catch (IOException failed) {
            throw new CompletionException(failed);
        }
        if (action == Next.DONE || action == Next.WAIT) {
            inFlight.remove(id);
            fresh.remove(id);
            pending = ledger.hasPending();
            if (action == Next.DONE) {
                if (source != null) source.completed(id);
                if (target != null) target.completed(id);
                var watcher = watchers.remove(id);
                if (watcher != null) watcher.complete(ledger.entry(id));
            }
            return;
        }
        boolean fromSource = action == Next.DEBIT_SOURCE || action == Next.SETTLE_SOURCE || action == Next.ROLLBACK_SOURCE;
        var proof = switch (action) {
            case CREDIT_TARGET -> debit.receipt();
            case SETTLE_SOURCE, ROLLBACK_SOURCE -> credit.receipt();
            default -> null;
        };
        var port = fromSource ? source : target;
        var applied = port.execute(tx, action, proof).copy()
            .completeOnTimeout(null, 800, TimeUnit.MILLISECONDS).exceptionally(failed -> null);
        resume(applied, receipt -> {
            if (receipt == null || receipt.equals(fromSource ? debit.receipt() : credit.receipt())
                    || action == Next.ROLLBACK_SOURCE && receipt.state() == ReceiptState.DEBITED) {
                // Never retry an ambiguous debit blindly. Reconcile by id on a later tick.
                fresh.remove(id);
                inFlight.remove(id);
                return;
            }
            var update = Observation.confirmed(receipt);
            advance(tx, source, target, fromSource ? new Evidence(update, credit) : new Evidence(debit, update));
        });
    }

    private <T> void resume(CompletableFuture<T> result, Consumer<T> continuation) {
        result.whenCompleteAsync((value, error) -> {
            if (closed || failure != null) return;
            if (error != null) { failure = error; return; }
            try { continuation.accept(value); }
            catch (RuntimeException failed) { failure = failed; }
        }, worker);
    }

    private static CompletableFuture<Observation> observe(Port port, Transfer transfer) {
        if (port == null) return CompletableFuture.completedFuture(Observation.unavailable());
        return port.observe(transfer).copy().completeOnTimeout(Observation.unavailable(), 800, TimeUnit.MILLISECONDS)
            .exceptionally(failed -> Observation.unavailable());
    }

    public Throwable failure() { return failure; }
    public boolean idle() { return failure == null && submissions.get() == 0 && !pending; }

    public synchronized CompletableFuture<Void> closeAsync() {
        if (closed) return terminated;
        closed = true;
        worker.execute(() -> {
            try {
                watchers.values().forEach(future -> future.cancel(false));
                watchers.clear();
                ledger.close();
                terminated.complete(null);
            } catch (IOException | RuntimeException failed) {
                failure = failed;
                terminated.completeExceptionally(failed);
            }
        });
        worker.shutdown();
        return terminated;
    }

    @Override public void close() { closeAsync(); }
}
