package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Next;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Observation;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Receipt;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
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

/** Schedules bounded settlement on a worker. A port never acknowledges an undurable endpoint operation. */
public final class BlockBoxCapabilityBridge implements AutoCloseable {
    /** A mod can opt its native tile into automatic transfer by guaranteeing same-chunk balance storage. */
    public interface SameChunkCapabilities {}
    public interface Port {
        CompletableFuture<Observation> observe(Transfer transfer);
        CompletableFuture<Receipt> execute(Transfer transfer, Next action, Receipt proof);
    }

    private volatile BlockBoxManifest manifest;
    void geometry(BlockBoxManifest next) { manifest = next; }
    private final Function<Endpoint, Port> ports;
    private final BoundaryTransferLedger ledger;
    private final ExecutorService worker;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicInteger submissions = new AtomicInteger();
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();
    private final Set<UUID> fresh = new HashSet<>();
    private volatile Throwable failure;
    private volatile boolean closed, pending;

    /** Open on a worker before binding to the server tick. */
    public BlockBoxCapabilityBridge(Path ledgerPath, BlockBoxManifest manifest, Function<Endpoint, Port> ports) throws IOException {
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

    public synchronized CompletableFuture<BoundaryTransferLedger.Entry> submit(Transfer transfer) {
        transfer.validateFor(manifest);
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("方块盒转运账本已关闭"));
        submissions.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            try {
                boolean newTransfer = ledger.entry(transfer.txId()) == null;
                var entry = ledger.begin(transfer);
                if (newTransfer) fresh.add(transfer.txId());
                return entry;
            } catch (IOException failed) {
                throw new CompletionException(failed);
            } finally {
                pending = ledger.hasPending();
                submissions.decrementAndGet();
            }
        }, worker);
    }

    public synchronized void tick(long gameTime) {
        if (closed || failure != null || (gameTime & 3) != 0 || !running.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                for (UUID id : ledger.work(BoundaryTransferLedger.MAX_WORK_PER_TICK)) {
                    var transfer = ledger.entry(id).transfer();
                    var source = ports.apply(transfer.source());
                    var target = ports.apply(transfer.target());
                    var debit = observe(source, transfer);
                    var credit = observe(target, transfer);
                    if (!debit.reachable() || !credit.reachable()) fresh.remove(id);
                    var action = fresh.contains(id) ? ledger.advance(id, debit, credit) : ledger.recover(id, debit, credit);
                    switch (action) {
                        case DEBIT_SOURCE -> { if (execute(source, transfer, action, null) == null) fresh.remove(id); }
                        case REJECT_TARGET -> execute(target, transfer, action, null);
                        case CREDIT_TARGET -> execute(target, transfer, action, debit.receipt());
                        case ROLLBACK_SOURCE, SETTLE_SOURCE -> execute(source, transfer, action, credit.receipt());
                        case DONE -> fresh.remove(id);
                        case WAIT -> { }
                    }
                }
            } catch (IOException | RuntimeException failed) {
                failure = failed;
            } finally {
                pending = ledger.hasPending();
                running.set(false);
            }
        });
    }

    private static Observation observe(Port port, Transfer transfer) {
        if (port == null) return Observation.unavailable();
        return port.observe(transfer).completeOnTimeout(Observation.unavailable(), 800, TimeUnit.MILLISECONDS)
            .exceptionally(failed -> Observation.unavailable()).join();
    }

    private static Receipt execute(Port port, Transfer transfer, Next task, Receipt proof) {
        return port == null ? null
            : port.execute(transfer, task, proof).completeOnTimeout(null, 800, TimeUnit.MILLISECONDS).exceptionally(failed -> null).join();
    }

    public Throwable failure() { return failure; }
    public boolean idle() { return failure == null && submissions.get() == 0 && !pending; }

    /**
     * Real capabilities must store their balance in this tile's own chunk. A Forge facade to a controller,
     * global storage or another chunk needs a port that offers its own atomic persistence.
     */
    public static Port nativeEndpoint(ServerLevel level, BlockPos pos, Direction face, boolean ownChunkStorage) {
        return new BlockBoxNativePort(level, pos, face, ownChunkStorage);
    }

    public synchronized CompletableFuture<Void> closeAsync() {
        if (closed) return terminated;
        closed = true;
        worker.execute(() -> {
            try {
                ledger.close();
                terminated.complete(null);
            } catch (IOException failed) {
                failure = failed;
                terminated.completeExceptionally(failed);
            }
        });
        worker.shutdown();
        return terminated;
    }

    @Override public void close() { closeAsync(); }
}
