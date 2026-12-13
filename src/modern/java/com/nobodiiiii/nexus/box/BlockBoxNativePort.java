package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class BlockBoxNativePort implements BlockBoxCapabilityBridge.Port {
    private static final java.lang.reflect.Field WORKER = NativeField.find("方块盒原生存档", ChunkStorage.class, "worker", "f_63495_");
    private final ServerLevel level;
    private final BlockPos pos;
    private final Direction face;
    private final boolean ownChunkStorage;
    private final boolean automatic;
    private boolean committing, uncertain;

    BlockBoxNativePort(ServerLevel level, BlockPos pos, Direction face, boolean ownChunkStorage) {
        this(level, pos, face, ownChunkStorage, false);
    }

    BlockBoxNativePort(ServerLevel level, BlockPos pos, Direction face, boolean ownChunkStorage, boolean automatic) {
        this.level = level;
        this.pos = pos.immutable();
        this.face = face;
        this.ownChunkStorage = ownChunkStorage;
        this.automatic = automatic;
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
        return onServer(() -> start(tx, action, proof)).thenCompose(future -> future);
    }

    private CompletableFuture<Receipt> start(Transfer tx, Next action, Receipt proof) {
        Access access = access(tx);
        if (access == null || WORKER == null) return CompletableFuture.completedFuture(null);
        boolean source = action == Next.DEBIT_SOURCE || action == Next.ROLLBACK_SOURCE || action == Next.SETTLE_SOURCE;
        var session = BlockBoxWorldStore.session(level);
        var expected = source ? tx.source() : tx.target();
        if (!matches(session.instance(), expected) || proof != null && !proof.transfer().equals(tx))
            throw new IllegalArgumentException("边界转运与本地执行端不符");
        Receipt previous = access.receipts.read(tx);
        if (previous != null && previous.state() != ReceiptState.DEBITED) return CompletableFuture.completedFuture(previous);

        BlockEntity tile = access.tile;
        var before = tile == null ? null : tile.saveWithFullMetadata();
        ZoneProxyBlockEntity proxy = tile instanceof ZoneProxyBlockEntity p ? p : null;
        boolean incoming = !source;
        var oldBuffer = proxy == null ? null : proxy.checkpoint(incoming);
        try {
            Receipt result;
            if (proxy != null) {
                if (oldBuffer == null) return CompletableFuture.completedFuture(null);
                var update = switch (action) {
                    case DEBIT_SOURCE -> oldBuffer.debit(tx);
                    case CREDIT_TARGET -> oldBuffer.credit(proof, tx.resource().kind() == Kind.ITEM
                        ? itemLimit(tx.resource()) : ZoneProxyBlockEntity.SLOT_LIMIT);
                    case REJECT_TARGET -> oldBuffer.reject(tx);
                    case ROLLBACK_SOURCE, SETTLE_SOURCE -> oldBuffer.finish(proof);
                    default -> throw new IllegalArgumentException("无效代理转运动作");
                };
                result = update.receipt();
                if (result == null || result.equals(previous)) return CompletableFuture.completedFuture(result);
                proxy.installCheckpoint(incoming, update.state());
                proxy.freezeForCheckpoint();
            } else {
                if (!access.real && source) return CompletableFuture.completedFuture(null);
                result = executeReal(tile, tx, action, proof, previous, before);
                if (result == null || result.equals(previous)) return CompletableFuture.completedFuture(result);
                if (tile != null) tile.setChanged();
            }
            access.receipts.record(tx, result);
            access.chunk.setUnsaved(true);
            var disk = (IOWorker) WORKER.get(level.getChunkSource().chunkMap);
            var snapshot = ChunkSerializer.write(level, access.chunk);
            BlockBoxChunkReceipts.save(access.chunk, snapshot);
            committing = true;
            var completed = new CompletableFuture<Receipt>();
            disk.store(access.chunk.getPos(), snapshot).thenCompose(ignored -> disk.synchronize(true))
                .whenComplete((ignored, failed) -> level.getServer().execute(() -> {
                    committing = false;
                    if (failed != null) {
                        uncertain = true;
                        completed.completeExceptionally(failed);
                    } else {
                        if (proxy != null) proxy.installCheckpoint(incoming, proxy.checkpoint(incoming));
                        completed.complete(result);
                    }
                }));
            return completed;
        } catch (IllegalAccessException | RuntimeException failed) {
            if (committing) uncertain = true;
            else {
                access.receipts.record(tx, previous);
                if (tile != null) tile.load(before);
                if (proxy != null && oldBuffer != null) proxy.installCheckpoint(incoming, oldBuffer);
            }
            return CompletableFuture.failedFuture(failed);
        }
    }

    private Receipt executeReal(BlockEntity tile, Transfer tx, Next action, Receipt proof, Receipt previous, CompoundTag before) {
        return switch (action) {
            case DEBIT_SOURCE -> {
                if (previous != null) yield previous;
                yield moveExactly(tile, tx.resource(), false, before) ? new Receipt(tx, ReceiptState.DEBITED) : null;
            }
            case CREDIT_TARGET -> {
                require(proof, ReceiptState.DEBITED);
                yield new Receipt(tx, moveExactly(tile, tx.resource(), true, before) ? ReceiptState.CREDITED : ReceiptState.REJECTED);
            }
            case REJECT_TARGET -> new Receipt(tx, ReceiptState.REJECTED);
            case SETTLE_SOURCE -> {
                require(proof, ReceiptState.CREDITED);
                if (previous == null) throw new IllegalStateException("原生源端缺少预留回执");
                yield new Receipt(tx, ReceiptState.SETTLED);
            }
            case ROLLBACK_SOURCE -> {
                require(proof, ReceiptState.REJECTED);
                yield previous == null || moveExactly(tile, tx.resource(), true, before) ? new Receipt(tx, ReceiptState.ROLLED_BACK) : null;
            }
            default -> throw new IllegalArgumentException("无效原生转运动作");
        };
    }

    private static void require(Receipt receipt, ReceiptState expected) {
        if (receipt == null || receipt.state() != expected) throw new IllegalArgumentException("缺少对应的转运回执");
    }

    private boolean moveExactly(BlockEntity tile, Resource resource, boolean put, CompoundTag before) {
        if (tile == null || resource.amount() > Integer.MAX_VALUE) return false;
        int amount = (int) resource.amount();
        if (move(tile, resource, amount, put, true) != amount) return false;
        if (move(tile, resource, amount, put, false) == amount) return true;
        tile.load(before);
        tile.setChanged();
        return false;
    }

    private int move(BlockEntity tile, Resource resource, int amount, boolean put, boolean simulate) {
        return switch (resource.kind()) {
            case ITEM -> {
                var requested = BoxCapabilities.item(resource.id(), resource.nbt(), amount);
                var handler = BoxCapabilities.find(tile, BoxPlatform.items(), face);
                if (requested.isEmpty() || handler == null) yield 0;
                int remain = amount;
                for (int slot = 0; slot < handler.getSlots() && remain > 0; slot++) {
                    if (put) {
                        var portion = requested.copy();
                        portion.setCount(remain);
                        remain = handler.insertItem(slot, portion, simulate).getCount();
                    } else {
                        var candidate = handler.extractItem(slot, remain, true);
                        if (candidate.isEmpty() || !same(resource, BoxCapabilities.resource(candidate, candidate.getCount()))) continue;
                        var taken = simulate ? candidate : handler.extractItem(slot, remain, false);
                        if (!taken.isEmpty() && !same(resource, BoxCapabilities.resource(taken, taken.getCount()))) yield 0;
                        remain -= taken.getCount();
                    }
                }
                yield amount - remain;
            }
            case FLUID -> {
                var requested = BoxCapabilities.fluid(resource.id(), resource.nbt(), amount);
                var handler = BoxCapabilities.find(tile, BoxPlatform.fluids(), face);
                if (requested.isEmpty() || handler == null) yield 0;
                var action = simulate ? net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.SIMULATE
                    : net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.EXECUTE;
                if (put) yield handler.fill(requested, action);
                var drained = handler.drain(requested, action);
                yield drained.isFluidEqual(requested) ? drained.getAmount() : 0;
            }
            case ENERGY -> {
                var handler = BoxCapabilities.find(tile, BoxPlatform.energy(), face);
                yield handler == null ? 0 : put ? handler.receiveEnergy(amount, simulate) : handler.extractEnergy(amount, simulate);
            }
        };
    }

    private static boolean same(Resource requested, Resource actual) {
        return requested.id().equals(actual.id()) && requested.nbt().equals(actual.nbt());
    }

    private static int itemLimit(Resource resource) {
        var item = BoxCapabilities.item(resource.id(), resource.nbt(), 1);
        return item.isEmpty() ? 0 : item.getMaxStackSize();
    }

    static Resource offer(BlockEntity tile, Kind kind) {
        if (!BoxPlatform.atomicStorage(tile)) return null;
        try {
            return switch (kind) {
                case ITEM -> {
                    var handler = BoxCapabilities.find(tile, BoxPlatform.items(), null);
                    Resource item = null;
                    if (handler != null) for (int slot = 0; slot < Math.min(handler.getSlots(), 256); slot++) {
                        var stack = handler.extractItem(slot, 8, true);
                        if (!stack.isEmpty()) { item = BoxCapabilities.resource(stack, stack.getCount()); break; }
                    }
                    yield item;
                }
                case FLUID -> {
                    var tank = BoxCapabilities.find(tile, BoxPlatform.fluids(), null);
                    var found = tank == null ? net.minecraftforge.fluids.FluidStack.EMPTY
                        : tank.drain(250, net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.SIMULATE);
                    yield found.isEmpty() ? null : BoxCapabilities.resource(found, found.getAmount());
                }
                case ENERGY -> {
                    var storage = BoxCapabilities.find(tile, BoxPlatform.energy(), null);
                    int available = storage == null ? 0 : storage.extractEnergy(256, true);
                    yield available > 0 ? Resource.energy(available) : null;
                }
            };
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
    }

    private record Access(LevelChunk chunk, BlockBoxChunkReceipts receipts, BlockEntity tile, boolean real) {}

    private Access access(Transfer transfer) {
        var session = BlockBoxWorldStore.session(level);
        if (session == null || session.manifest().state() != BlockBoxManifest.State.ACTIVE || committing || uncertain) return null;
        transfer.validateFor(session.manifest());
        if (!matches(session.instance(), transfer.source()) && !matches(session.instance(), transfer.target())) return null;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return null;
        var records = BlockBoxChunkReceipts.of(chunk);
        if (records == null) return null;
        var tile = level.getBlockEntity(pos);
        boolean real = session.owns(pos) && (ownChunkStorage || automatic && BoxPlatform.atomicStorage(tile));
        return new Access(chunk, records, tile instanceof ZoneProxyBlockEntity || real ? tile : null, real);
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
