package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;

/** Receipt and retry rules are identical for all native stores, irrespective of Forge's capability API. */
public final class TransferActions {
    private TransferActions() {}

    public static Resource outgoing(BoundaryBufferState source, Kind kind) {
        return switch (kind) {
            case ITEM -> source.items().stream().filter(item -> item.amount() > 0)
                .map(BoundaryBufferState.Stack::resource).findFirst().orElse(null);
            case FLUID -> {
                var tank = source.fluid();
                yield tank.amount() == 0 ? null : new Resource(kind, tank.fluidId(), tank.amount(), tank.nbt());
            }
            case ENERGY -> source.energy().stored() == 0 ? null : Resource.energy(source.energy().stored());
        };
    }

    public static BoundaryBufferState.TransferResult buffer(BoundaryBufferState old, Transfer tx, Next action,
            Receipt proof, boolean canCredit, int itemLimit) {
        return switch (action) {
            case DEBIT_SOURCE -> old.debit(tx);
            case CREDIT_TARGET -> canCredit ? old.credit(proof, itemLimit) : old.reject(tx);
            case REJECT_TARGET -> old.reject(tx);
            case ROLLBACK_SOURCE, SETTLE_SOURCE -> old.finish(proof);
            default -> throw new IllegalArgumentException("无效代理转运动作");
        };
    }

    @FunctionalInterface
    public interface Move {
        long apply(boolean insert, long requested);
    }

    private static long execute(Move move, boolean insert, long requested) {
        long moved = move.apply(insert, requested);
        if (moved < 0 || moved > requested) throw new IllegalStateException("原生接口返回的转运数量越界");
        return moved;
    }

    /** Native endpoints always face a buffer. A pull stages the actual debit in full.
     * A push may accept only part of the offer. Its source is still reserved until settlement. */
    public static Receipt nativeOperation(Transfer tx, Next action, Receipt proof, Receipt previous, Move move) {
        if (proof != null && !tx.equals(proof.transfer()) || previous != null && !tx.equals(previous.transfer()))
            throw new IllegalArgumentException("转运回执不匹配");
        if (previous != null && (previous.state() != ReceiptState.DEBITED || action == Next.DEBIT_SOURCE)) return previous;
        return switch (action) {
            case DEBIT_SOURCE -> {
                long taken = execute(move, false, tx.resource().amount());
                yield taken == 0 ? null : new Receipt(tx, ReceiptState.DEBITED, taken);
            }
            case CREDIT_TARGET -> {
                require(proof, ReceiptState.DEBITED);
                long accepted = execute(move, true, proof.amount());
                yield new Receipt(tx, accepted == 0 ? ReceiptState.REJECTED : ReceiptState.CREDITED, accepted);
            }
            case REJECT_TARGET -> new Receipt(tx, ReceiptState.REJECTED);
            case SETTLE_SOURCE -> {
                require(proof, ReceiptState.CREDITED);
                if (previous == null || previous.amount() != proof.amount())
                    throw new IllegalStateException("原生端扣减与代理入账数量不符");
                yield new Receipt(tx, ReceiptState.SETTLED, proof.amount());
            }
            case ROLLBACK_SOURCE -> {
                require(proof, ReceiptState.REJECTED);
                if (previous == null) yield new Receipt(tx, ReceiptState.ROLLED_BACK);
                long left = previous.amount() - execute(move, true, previous.amount());
                yield left == 0 ? new Receipt(tx, ReceiptState.ROLLED_BACK) : new Receipt(tx, ReceiptState.DEBITED, left);
            }
            default -> throw new IllegalArgumentException("无效原生转运动作");
        };
    }

    private static void require(Receipt receipt, ReceiptState expected) {
        if (receipt == null || receipt.state() != expected) throw new IllegalArgumentException("缺少对应的转运回执");
    }

}
