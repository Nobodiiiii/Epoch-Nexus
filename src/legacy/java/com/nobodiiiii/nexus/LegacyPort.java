package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import net.minecraft.tileentity.TileEntity;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Resolve the endpoint on the integrated thread on every call, never retain a mod's handler. */
final class LegacyPort implements BlockBoxCapabilityBridge.Port {
    private final LegacyBox box;
    private final Endpoint endpoint;
    LegacyPort(LegacyBox box, Endpoint endpoint) { this.box = box; this.endpoint = endpoint; }

    private boolean valid() {
        return box.owner.box == box && !box.owner.ended && endpoint.instanceId().equals(box.instance())
            && LegacyBlocks.loaded(box.world, endpoint.x() >> 4, endpoint.z() >> 4);
    }

    private <T> CompletableFuture<T> onServer(Supplier<T> action) {
        CompletableFuture<T> answer = new CompletableFuture<>();
        Runnable run = () -> {
            try { answer.complete(action.get()); }
            catch (Throwable failed) { answer.completeExceptionally(failed); }
        };
        if (Thread.currentThread() == box.owner.thread) run.run();
        else if (box.owner.ended || !box.owner.tasks.offer(run))
            answer.completeExceptionally(new IllegalStateException("资源处理队列不可用"));
        return answer;
    }

    private LegacyReceipts records() { return LegacyReceipts.of(box.world, endpoint.x(), endpoint.z()); }
    private void dirty() { LegacyBlocks.dirty(LegacyBlocks.chunk(box.world, endpoint.x() >> 4, endpoint.z() >> 4)); }

    @Override public CompletableFuture<Observation> observe(Transfer tx) {
        return onServer(() -> {
            if (!valid()) return Observation.unavailable();
            tx.validateFor(box.manifest());
            Receipt receipt = records().read(tx);
            return receipt == null ? Observation.absent() : Observation.confirmed(receipt);
        });
    }

    @Override public CompletableFuture<Receipt> execute(Transfer tx, Next action, Receipt proof) {
        return onServer(() -> {
            if (!valid() || action == Next.DEBIT_SOURCE && !box.live()) return null;
            tx.validateFor(box.manifest());
            boolean source = action == Next.DEBIT_SOURCE || action == Next.ROLLBACK_SOURCE || action == Next.SETTLE_SOURCE;
            if (!endpoint.equals(source ? tx.source() : tx.target()) || proof != null && !proof.transfer().equals(tx))
                throw new IllegalArgumentException("Invalid resource authorization");
            LegacyReceipts records = records();
            Receipt prior = records.read(tx);
            if (prior != null && (prior.state() != ReceiptState.DEBITED || action == Next.DEBIT_SOURCE)) return prior;
            boolean local = box.owns(endpoint.x(), endpoint.y(), endpoint.z());
            TileEntity tile = local ? LegacyTerrainAccess.existing(box.world,endpoint.x(),endpoint.y(),endpoint.z())
                : box.proxyAt(com.nobodiiiii.nexus.zone.ZoneCells.pack(endpoint.x(),endpoint.y(),endpoint.z()));
            Receipt result;
            if (tile instanceof LegacyBuffer) result = ((LegacyBuffer)tile).transfer(tx, action, proof, source);
            else {
                result = TransferActions.nativeOperation(tx, action, proof, prior, (put, amount) -> {
                    if (!local) return 0;
                    TileEntity provider=box.provider(endpoint.x(),endpoint.y(),endpoint.z());
                    int moved=LegacyResources.move(provider,tx.face(),tx.resource(),amount,put);
                    if (moved>0 && provider!=null) provider.markDirty();
                    return moved;
                });
            }
            if (result != null) {
                records.record(result);
                dirty();
            }
            return result;
        });
    }

    @Override public void completed(UUID id) {
        onServer(() -> {
            if (valid() && records().completed(id)) dirty();
            return null;
        });
    }
}
