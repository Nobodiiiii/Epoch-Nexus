package com.nobodiiiii.nexus.box;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Receipt;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.ReceiptState;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.ResourceKey;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable local buffer. A debit holds capacity and hides stock until the target credits or rejects it.
 * Native proxies retain only open reservations here. Their chunk holds the in-flight transaction receipts.
 */
public final class BoundaryBufferState {
    public static final int MAX_ITEM_SLOTS = 64;
    private static final int ALL_SLOTS = -1;

    public record Stack(Resource resource) {
        private static final Stack EMPTY = new Stack(null);

        public String id() { return resource==null ? "" : resource.id(); }
        public long amount() { return resource==null ? 0 : resource.amount(); }
        public String nbt() { return resource==null ? "" : resource.nbt(); }
        private boolean matches(Resource other) { return resource!=null && resource.sameIdentity(other); }
        private Stack count(long count) { return stack(resource,count); }
        private JsonObject json() {
            if (resource==null) return AtomicFiles.objectOf("id","","amount",0,"nbt","");
            var data=resource.json();
            data.remove("kind");
            return data;
        }
    }

    public record FluidTank(String fluidId, long amount, long capacity, String nbt) {}
    public record EnergyBuffer(long stored, long capacity) {}
    public record Mutation(BoundaryBufferState state, long amount) {}
    /** An unfilled debit returns no receipt. The caller may retry or reject the target before canceling. */
    public record TransferResult(BoundaryBufferState state, Receipt receipt) {}

    private static final ResourceKey ENERGY_KEY=Resource.energy(1).key();

    private final Endpoint endpoint;
    private final List<Stack> items;
    private final int itemSlotCapacity;
    private final Stack fluid;
    private final long fluidCapacity, energy, energyCapacity;
    private final Map<UUID, Receipt> receipts;
    private final Map<ResourceKey, Long> reservations;

    /** Public handlers use signed int counts. Keep identities bounded, independently of the quantity held. */
    public static BoundaryBufferState proxy(Endpoint endpoint) {
        return new BoundaryBufferState(endpoint, BoxWire.Stock.SLOTS, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    public BoundaryBufferState proxyCapacity() {
        if (itemSlotCapacity == Integer.MAX_VALUE && fluidCapacity == Integer.MAX_VALUE && energyCapacity == Integer.MAX_VALUE)
            return this;
        return new BoundaryBufferState(endpoint, items, Integer.MAX_VALUE, fluid, Integer.MAX_VALUE, energy,
            Integer.MAX_VALUE, receipts, reservations);
    }

    public BoundaryBufferState(Endpoint endpoint, int slots, int itemSlotCapacity, long fluidCapacity, long energyCapacity) {
        this(Objects.requireNonNull(endpoint), emptySlots(slots), itemSlotCapacity, Stack.EMPTY, fluidCapacity,
            0, energyCapacity, Map.of(), Map.of());
        if (itemSlotCapacity < 1 || fluidCapacity < 0 || energyCapacity < 0)
            throw new IllegalArgumentException("边界微缓冲容量无效");
    }

    private BoundaryBufferState(Endpoint endpoint, List<Stack> items, int itemSlotCapacity, Stack fluid, long fluidCapacity,
                                long energy, long energyCapacity, Map<UUID, Receipt> receipts, Map<ResourceKey, Long> reservations) {
        this.endpoint = endpoint;
        this.items = items;
        this.itemSlotCapacity = itemSlotCapacity;
        this.fluid = fluid;
        this.fluidCapacity = fluidCapacity;
        this.energy = energy;
        this.energyCapacity = energyCapacity;
        this.receipts = receipts;
        this.reservations = reservations;
    }

    private static List<Stack> emptySlots(int slots) {
        if (slots < 0 || slots > MAX_ITEM_SLOTS) throw new IllegalArgumentException("边界物品槽数超出范围");
        return Collections.nCopies(slots, Stack.EMPTY);
    }

    public Endpoint endpoint() { return endpoint; }
    public int itemSlotCapacity() { return itemSlotCapacity; }

    /** The chunk owns replay protection. A proxy needs only outstanding debit reservations. */
    public BoundaryBufferState reservationsOnly() {
        if (receipts.isEmpty()) return this;
        Map<UUID, Receipt> open = Map.of();
        if (!reservations.isEmpty()) {
            var held = new HashMap<UUID, Receipt>();
            receipts.forEach((id, receipt) -> {
                if (receipt.state() == ReceiptState.DEBITED) held.put(id, receipt);
            });
            if (held.size() == receipts.size()) return this;
            open = Map.copyOf(held);
        }
        return new BoundaryBufferState(endpoint, items, itemSlotCapacity, fluid, fluidCapacity, energy,
            energyCapacity, open, reservations);
    }
    public Receipt receipt(UUID txId) { return receipts.get(txId); }
    public boolean reserved() { return !reservations.isEmpty(); }

    public boolean hasCustody() {
        if (fluid.amount() != 0 || energy != 0) return true;
        for (var slot : items) if (slot.amount() != 0) return true;
        return false;
    }

    /** Includes reserved stock, even if no part of it is currently extractable. */
    public boolean holds(Kind kind) {
        return switch (kind) {
            case ITEM -> items.stream().anyMatch(stack -> stack.amount() != 0);
            case FLUID -> fluid.amount() != 0;
            case ENERGY -> energy != 0;
        };
    }

    public List<Stack> items() {
        if (reservations.isEmpty()) return items;
        var held = new HashMap<>(reservations);
        var visible = new ArrayList<>(items);
        for (int i = items.size() - 1; i >= 0; i--) {
            var stack = items.get(i);
            if (stack.resource()==null) continue;
            var key = stack.resource().key();
            long reserved = held.getOrDefault(key, 0L);
            if (reserved == 0) continue;
            long hidden = Math.min(reserved, stack.amount());
            visible.set(i, stack.count(stack.amount() - hidden));
            held.put(key, reserved - hidden);
        }
        return List.copyOf(visible);
    }

    public FluidTank fluid() {
        long available = fluid.resource()==null ? 0 : fluid.amount() - reservations.getOrDefault(fluid.resource().key(),0L);
        return new FluidTank(available == 0 ? "" : fluid.id(), available, fluidCapacity, available == 0 ? "" : fluid.nbt());
    }

    public EnergyBuffer energy() {
        return new EnergyBuffer(energy - reservations.getOrDefault(ENERGY_KEY, 0L), energyCapacity);
    }

    public Mutation insert(Resource resource) { return mutate(resource, resource.amount(), true, ALL_SLOTS); }
    public Mutation extract(Resource resource) { return mutate(resource, Math.min(resource.amount(), available(resource)), false, ALL_SLOTS); }

    public Mutation insertItem(int slot, Resource resource) {
        Objects.checkIndex(slot, items.size());
        requireItem(resource);
        return mutate(resource, resource.amount(), true, slot);
    }

    public Mutation extractItem(int slot, Resource resource) {
        Objects.checkIndex(slot, items.size());
        requireItem(resource);
        Stack stack = items().get(slot);
        return mutate(resource, stack.matches(resource) ? Math.min(resource.amount(), stack.amount()) : 0, false, slot);
    }

    private static void requireItem(Resource resource) {
        if (resource.kind() != Kind.ITEM) throw new IllegalArgumentException("此操作需要物品资源");
    }

    public TransferResult debit(Transfer transfer) {
        Receipt prior = checked(transfer, true);
        if (prior != null) return new TransferResult(this, prior);
        if (available(transfer.resource()) < transfer.resource().amount()) return new TransferResult(this, null);
        return record(transfer, ReceiptState.DEBITED);
    }

    public TransferResult credit(Receipt durableDebit) {
        return credit(durableDebit, itemSlotCapacity);
    }

    public TransferResult credit(Receipt durableDebit, int nativeItemLimit) {
        if (durableDebit.state() != ReceiptState.DEBITED) throw new IllegalArgumentException("入账需要源端预留回执");
        var transfer = durableDebit.transfer();
        Receipt prior = checked(transfer, false);
        if (prior != null) return new TransferResult(this, prior);
        var resource = transfer.resource().withAmount(durableDebit.amount());
        var inserted = resource.kind() == Kind.ITEM
            ? mutateItems(resource, resource.amount(), true, ALL_SLOTS, Math.max(0, Math.min(itemSlotCapacity, nativeItemLimit)))
            : insert(resource);
        return inserted.amount == resource.amount() ? inserted.state.record(transfer, ReceiptState.CREDITED, resource.amount())
            : record(transfer, ReceiptState.REJECTED);
    }

    public TransferResult reject(Transfer transfer) {
        Receipt prior = checked(transfer, false);
        return prior == null ? record(transfer, ReceiptState.REJECTED) : new TransferResult(this, prior);
    }

    /** Only a matching rejection releases the source reservation without consuming it. */
    public TransferResult finish(Receipt durableTarget) {
        var transfer = durableTarget.transfer();
        var prior = checked(transfer, true);
        if (durableTarget.state() == ReceiptState.REJECTED) {
            if (prior != null && prior.state() == ReceiptState.SETTLED) throw new IllegalStateException("已结算转运不能回滚");
            if (prior != null && prior.state() == ReceiptState.ROLLED_BACK) return new TransferResult(this, prior);
            return record(transfer, ReceiptState.ROLLED_BACK);
        }
        if (durableTarget.state() != ReceiptState.CREDITED || prior == null || prior.state() == ReceiptState.ROLLED_BACK)
            throw new IllegalStateException("缺少可结算的源端资源预留");
        if (prior.state() == ReceiptState.SETTLED) {
            if (prior.amount() != durableTarget.amount()) throw new IllegalStateException("转运结算数量发生变化");
            return new TransferResult(this, prior);
        }
        // Debit hides the full offer. Only consume the accepted portion, then expose the rest.
        var resource = transfer.resource().withAmount(durableTarget.amount());
        var settled = mutate(resource, resource.amount(), false, ALL_SLOTS);
        if (settled.amount != resource.amount()) throw new IllegalStateException("转运预留与源端资源不符");
        return settled.state.record(transfer, ReceiptState.SETTLED, resource.amount());
    }

    private Receipt checked(Transfer transfer, boolean source) {
        if (!endpoint.equals(source ? transfer.source() : transfer.target()))
            throw new IllegalArgumentException("转运与当前微缓冲端点不符");
        Receipt prior = receipts.get(transfer.txId());
        if (prior != null && (!prior.transfer().equals(transfer) || prior.source() != source))
            throw new IllegalArgumentException("转运 ID 已绑定另一笔交易");
        return prior;
    }

    private TransferResult record(Transfer transfer, ReceiptState status) {
        return record(transfer, new Receipt(transfer, status));
    }

    private TransferResult record(Transfer transfer, ReceiptState status, long amount) {
        return record(transfer, new Receipt(transfer, status, amount));
    }

    private TransferResult record(Transfer transfer, Receipt receipt) {
        var journal = new HashMap<>(receipts);
        var prior = journal.put(transfer.txId(), receipt);
        var held = new HashMap<>(reservations);
        if (prior != null && prior.state() == ReceiptState.DEBITED) changeReservation(held, transfer.resource(), -1);
        if (receipt.state() == ReceiptState.DEBITED) changeReservation(held, transfer.resource(), 1);
        var next = new BoundaryBufferState(endpoint, items, itemSlotCapacity, fluid, fluidCapacity, energy, energyCapacity,
            Map.copyOf(journal), Map.copyOf(held));
        return new TransferResult(next, receipt);
    }

    private static void changeReservation(Map<ResourceKey, Long> held, Resource resource, int sign) {
        var key = resource.key();
        long count = Math.addExact(held.getOrDefault(key, 0L), sign * resource.amount());
        if (count == 0) held.remove(key);
        else held.put(key, count);
    }

    private long available(Resource resource) {
        var key = resource.key();
        return stock(key) - reservations.getOrDefault(key, 0L);
    }

    private long stock(ResourceKey key) {
        return switch (key.kind()) {
            case ENERGY -> energy;
            case FLUID -> key.matches(fluid.resource()) ? fluid.amount() : 0;
            case ITEM -> {
                long total = 0;
                for (var slot : items) if (key.matches(slot.resource())) total += slot.amount();
                yield total;
            }
        };
    }

    private Mutation mutate(Resource resource, long count, boolean insert, int slot) {
        if (count == 0) return new Mutation(this, 0);
        return switch (resource.kind()) {
            case ITEM -> mutateItems(resource, count, insert, slot, itemSlotCapacity);
            case FLUID -> {
                if (fluid.amount() > 0 && !fluid.matches(resource)) yield new Mutation(this, 0);
                long amount = Math.min(count, insert ? fluidCapacity - fluid.amount() : fluid.amount());
                long next = insert ? fluid.amount() + amount : fluid.amount() - amount;
                yield updated(items, stack(resource, next), energy, amount);
            }
            case ENERGY -> {
                long amount = Math.min(count, insert ? energyCapacity - energy : energy);
                yield updated(items, fluid, insert ? energy + amount : energy - amount, amount);
            }
        };
    }

    private Mutation mutateItems(Resource resource, long count, boolean insert, int slot, int slotLimit) {
        int start = slot == ALL_SLOTS ? 0 : slot, end = slot == ALL_SLOTS ? items.size() : slot + 1;
        var next = new ArrayList<>(items);
        long remaining = count;
        for (int i = start; i < end && remaining > 0; i++) {
            Stack previous = next.get(i);
            if (!previous.matches(resource) && !(insert && previous.amount() == 0)) continue;
            long change = Math.min(remaining, insert ? Math.max(0, slotLimit - previous.amount()) : previous.amount());
            if (change==0) continue;
            next.set(i, previous.amount()==0 ? stack(resource,change)
                : previous.count(insert ? previous.amount()+change : previous.amount()-change));
            remaining -= change;
        }
        return updated(List.copyOf(next), fluid, energy, count - remaining);
    }

    private static Stack stack(Resource resource, long amount) {
        return amount == 0 ? Stack.EMPTY : new Stack(resource.withAmount(amount));
    }

    private Mutation updated(List<Stack> nextItems, Stack nextFluid, long nextEnergy, long amount) {
        return new Mutation(amount == 0 ? this : new BoundaryBufferState(endpoint, nextItems, itemSlotCapacity, nextFluid,
            fluidCapacity, nextEnergy, energyCapacity, receipts, reservations), amount);
    }

    /** For worker-side persistence. A native save can embed the same checkpoint in its own atomic storage. */
    public void save(Path checkpoint) throws IOException { AtomicFiles.atomicJson(checkpoint, json()); }

    public static BoundaryBufferState load(Path checkpoint) throws IOException {
        try {
            return read(AtomicFiles.readObject(checkpoint));
        } catch (RuntimeException invalid) {
            throw new IOException("无效边界微缓冲检查点", invalid);
        }
    }

    public JsonObject json() {
        var slots = new JsonArray(items.size());
        for (var item : items) slots.add(item.json());
        var data = AtomicFiles.objectOf("schema", 1, "endpoint", endpoint.json(), "items", slots, "itemSlotCapacity", itemSlotCapacity,
            "fluid", fluid.json(), "fluidCapacity", fluidCapacity, "energy", energy, "energyCapacity", energyCapacity);
        if (!receipts.isEmpty()) {
            var operations = new JsonArray(receipts.size());
            receipts.values().stream().sorted(Comparator.comparing(r -> r.transfer().txId())).forEach(r -> operations.add(r.json()));
            data.add("operations", operations);
        }
        return data;
    }

    public static BoundaryBufferState read(JsonObject saved) {
        if (BoxJson.integer(saved.get("schema")) != 1) throw new IllegalArgumentException("不支持的微缓冲检查点格式");
        var endpoint = Endpoint.read(saved.getAsJsonObject("endpoint"));
        var slots = saved.getAsJsonArray("items");
        int itemCapacity = BoxJson.integer(saved.get("itemSlotCapacity"));
        long fluidCapacity = BoxJson.number(saved.get("fluidCapacity")), energyCapacity = BoxJson.number(saved.get("energyCapacity"));
        var items = new ArrayList<Stack>();
        if (slots.size() > MAX_ITEM_SLOTS || itemCapacity < 1 || fluidCapacity < 0 || energyCapacity < 0)
            throw new IllegalArgumentException("无效微缓冲检查点容量");
        for (var slot : slots) items.add(readStack(slot.getAsJsonObject(), Kind.ITEM, itemCapacity));
        var fluid = readStack(saved.getAsJsonObject("fluid"), Kind.FLUID, fluidCapacity);
        long energy = BoxJson.number(saved.get("energy"));
        if (energy < 0 || energy > energyCapacity) throw new IllegalArgumentException("微缓冲能量超出容量");
        var receipts = new HashMap<UUID, Receipt>();
        var held = new HashMap<ResourceKey, Long>();
        var operations = saved.has("operations") ? saved.getAsJsonArray("operations") : new JsonArray();
        for (var entry : operations) {
            var receipt = Receipt.read(entry.getAsJsonObject());
            if (!receipt.endpoint().equals(endpoint) || receipts.putIfAbsent(receipt.transfer().txId(), receipt) != null)
                throw new IllegalArgumentException("无效微缓冲回执记录");
            if (receipt.state() == ReceiptState.DEBITED) changeReservation(held, receipt.transfer().resource(), 1);
        }
        var state = new BoundaryBufferState(endpoint, List.copyOf(items), itemCapacity, fluid, fluidCapacity, energy, energyCapacity,
            Map.copyOf(receipts), Map.copyOf(held));
        for (var reservation : held.entrySet())
            if (reservation.getValue() > state.stock(reservation.getKey())) throw new IllegalArgumentException("预留资源多于现存数量");
        return state;
    }

    private static Stack readStack(JsonObject data, Kind kind, long capacity) {
        long amount=BoxJson.number(data.get("amount"));
        if (amount>capacity) throw new IllegalArgumentException("微缓冲堆栈超出容量");
        if (amount!=0) return new Stack(Resource.read(kind,data));
        if (!BoxJson.string(data.get("id")).isEmpty() || !BoxJson.string(data.get("nbt")).isEmpty()
                || data.has("limit") || data.has("icon")) throw new IllegalArgumentException("无效空槽");
        return Stack.EMPTY;
    }
}
