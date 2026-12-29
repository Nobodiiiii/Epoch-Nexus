package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class BlockBoxNativePort implements BlockBoxCapabilityBridge.Port {
    private final ServerLevel level;
    private final BlockPos pos;
    BlockBoxNativePort(ServerLevel level, BlockPos pos) {
        this.level = level;
        this.pos = pos.immutable();
    }

    @Override public CompletableFuture<Observation> observe(Transfer transfer) {
        return onServer(() -> {
            var access = access(transfer);
            if (access == null) return Observation.unavailable();
            var receipt = access.receipts.read(transfer);
            return receipt == null ? Observation.absent() : Observation.confirmed(receipt);
        });
    }

    @Override public CompletableFuture<Receipt> execute(Transfer tx, Next action, Receipt proof) {
        return onServer(() -> apply(tx, action, proof));
    }

    @Override public void completed(java.util.UUID id) {
        onServer(() -> {
            var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk != null) {
                var records = BlockBoxChunkReceipts.of(chunk);
                if (records != null && records.completed(id)) chunk.setUnsaved(true);
            }
            return null;
        });
    }

    private Receipt apply(Transfer tx, Next action, Receipt proof) {
        Access access = access(tx);
        if (access == null) return null;
        boolean source = action == Next.DEBIT_SOURCE || action == Next.ROLLBACK_SOURCE || action == Next.SETTLE_SOURCE;
        var session = BlockBoxWorldStore.session(level);
        if (action == Next.DEBIT_SOURCE && !session.live()) return null;
        if (!matches(session.instance(), source ? tx.source() : tx.target()) || proof != null && !proof.transfer().equals(tx))
            throw new IllegalArgumentException("边界转运与本地执行端不符");
        Receipt previous = access.receipts.read(tx);
        if (previous != null && (previous.state() != ReceiptState.DEBITED || action == Next.DEBIT_SOURCE)) return previous;

        // Inventory changes and their receipts become visible in the same server task.
        // Chunk serialization and disk scheduling belong exclusively to the normal world save.
        Receipt result;
        boolean local=session.owns(pos);
        var endpoint=local ? session.ports().resident(pos) : session.proxyAt(pos.asLong());
        if (endpoint instanceof ZoneProxyBlockEntity proxy) {
            boolean incoming = !source || tx.returning();
            var old = proxy.checkpoint(incoming);
            if (old == null || action == Next.DEBIT_SOURCE && !proxy.canDebit(tx)) return null;
            var update = TransferActions.buffer(old, tx, action, proof, proxy.canCredit(tx),
                action == Next.CREDIT_TARGET && tx.resource().kind() == Kind.ITEM ? itemLimit(tx.resource()) : ZoneProxyBlockEntity.SLOT_LIMIT);
            result = update.receipt();
            if (result == null) return null;
            if (result.state() == ReceiptState.CREDITED) proxy.received(tx);
            proxy.installCheckpoint(incoming, update.state().reservationsOnly());
            session.resources().changed(pos.asLong());
        } else {
            result = TransferActions.nativeOperation(tx, action, proof, previous, (put, amount) -> {
                if (!local || amount > Integer.MAX_VALUE) return 0;
                var tile=ModernPorts.provider(access.chunk,pos,access.chunk.getBlockState(pos));
                var handler=BoxCapabilities.handler(level,pos,tile,tx.resource().kind(),tx.face());
                if (handler==null) return 0;
                int moved = move(handler, tx.resource(), (int) amount, put, false);
                if (moved > 0 && tile != null) tile.setChanged();
                return moved;
            });
            if (result == null) return null;
        }
        access.receipts.record(tx, result);
        access.chunk.setUnsaved(true);
        return result;
    }

    static int move(Object storage, Resource resource, int amount, boolean put, boolean simulate) {
        return switch (resource.kind()) {
            case ITEM -> {
                var requested = ItemResources.unit(resource);
                var handler = (net.minecraftforge.items.IItemHandler) storage;
                if (requested.isEmpty() || handler == null) yield 0;
                int remain = amount;
                for (int slot = 0; slot < Math.min(256, handler.getSlots()) && remain > 0; slot++) {
                    if (put) {
                        var portion = requested.copy();
                        portion.setCount(remain);
                        remain = handler.insertItem(slot, portion, simulate).getCount();
                    } else {
                        var candidate = handler.extractItem(slot, remain, true);
                        if (candidate.isEmpty() || !resource.sameIdentity(ItemResources.capture(candidate))) continue;
                        var taken = simulate ? candidate : handler.extractItem(slot, remain, false);
                        if (!taken.isEmpty() && !resource.sameIdentity(ItemResources.capture(taken)))
                            throw new IllegalStateException("原生接口提取物品不匹配");
                        remain -= taken.getCount();
                    }
                }
                yield amount - remain;
            }
            case FLUID -> {
                var requested = BoxCapabilities.fluid(resource.id(), resource.nbt(), amount);
                var handler = (net.minecraftforge.fluids.capability.IFluidHandler) storage;
                if (requested.isEmpty() || handler == null) yield 0;
                var action = simulate ? net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.SIMULATE
                    : net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.EXECUTE;
                if (put) yield handler.fill(requested, action);
                var drained = handler.drain(requested, action);
                yield drained.isFluidEqual(requested) ? drained.getAmount() : 0;
            }
            case ENERGY -> {
                var handler = (net.minecraftforge.energy.IEnergyStorage) storage;
                yield handler == null ? 0 : put ? handler.receiveEnergy(amount, simulate) : handler.extractEnergy(amount, simulate);
            }
        };
    }

    private static int itemLimit(Resource resource) {
        var item = ItemResources.unit(resource);
        return item.isEmpty() ? 0 : Integer.MAX_VALUE;
    }

    private record Access(LevelChunk chunk, BlockBoxChunkReceipts receipts) {}

    private Access access(Transfer transfer) {
        var session = BlockBoxWorldStore.session(level);
        if (session == null || !session.canSettleTransfers()) return null;
        transfer.validateFor(session.manifest());
        if (!matches(session.instance(), transfer.source()) && !matches(session.instance(), transfer.target())) return null;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return null;
        var records = BlockBoxChunkReceipts.of(chunk);
        return records==null ? null : new Access(chunk,records);
    }

    private boolean matches(String instance, Endpoint endpoint) {
        return instance.equals(endpoint.instanceId()) && pos.getX() == endpoint.x() && pos.getY() == endpoint.y() && pos.getZ() == endpoint.z();
    }

    private <T> CompletableFuture<T> onServer(Supplier<T> action) {
        var future = new CompletableFuture<T>();
        level.getServer().execute(() -> {
            try { future.complete(action.get()); }
            catch (RuntimeException failed) { future.completeExceptionally(failed); }
        });
        return future;
    }
}
