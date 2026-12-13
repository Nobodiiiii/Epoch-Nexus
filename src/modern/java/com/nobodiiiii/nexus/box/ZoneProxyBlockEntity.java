package com.nobodiiiii.nexus.box;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;
import java.nio.charset.StandardCharsets;

/** Created only for a boundary proxy exposing at least one capability. */
public final class ZoneProxyBlockEntity extends BlockEntity {
    public static final int SLOTS = 4, SLOT_LIMIT = 64, TANK_CAPACITY = 1_000, ENERGY_CAPACITY = 10_000;
    private static final String BUFFER = "NexusBoundaryBuffer";
    private static final String INCOMING = "NexusBoundaryIncoming";
    private static final String MASK = "NexusBoundaryMask";
    private BoundaryBufferState buffer, incoming;
    private int mask;
    private boolean awaitingDurability;
    private LazyOptional<IItemHandler> items = LazyOptional.of(Items::new);
    private LazyOptional<IFluidHandler> fluids = LazyOptional.of(Fluids::new);
    private LazyOptional<IEnergyStorage> energy = LazyOptional.of(Energy::new);

    public ZoneProxyBlockEntity(BlockPos pos, BlockState state) { super(Nexus.ZONE_PROXY_ENTITY.get(), pos, state); }

    void bind(String instance, int capabilities) {
        var endpoint = new Endpoint(instance, worldPosition.getX(), worldPosition.getY(), worldPosition.getZ());
        if (buffer == null) buffer = new BoundaryBufferState(endpoint, SLOTS, SLOT_LIMIT, TANK_CAPACITY, ENERGY_CAPACITY);
        else if (!buffer.endpoint().equals(endpoint)) throw new IllegalStateException("代理缓存端点与原生位置不符");
        if (incoming == null) incoming = new BoundaryBufferState(endpoint, SLOTS, SLOT_LIMIT, TANK_CAPACITY, ENERGY_CAPACITY);
        int previous = mask;
        mask = capabilities;
        if (previous != mask) {
            invalidateCaps();
            reviveCaps();
            setChanged();
        }
    }

    BoundaryBufferState checkpoint(boolean credit) { return credit ? incoming : buffer; }
    boolean hasCustody() { return awaitingDurability || buffer != null && buffer.hasCustody() || incoming != null && incoming.hasCustody(); }
    boolean wouldDiscard(int newMask) { return (mask & ~newMask) != 0 && hasCustody(); }

    void freezeForCheckpoint() { awaitingDurability = true; }
    void installCheckpoint(boolean credit, BoundaryBufferState state) {
        if (buffer == null || !buffer.endpoint().equals(state.endpoint()))
            throw new IllegalArgumentException("代理检查点与端点不符");
        if (credit) incoming = state;
        else buffer = state;
        awaitingDurability = false;
        setChanged();
    }

    @Override public void load(CompoundTag data) {
        super.load(data);
        mask = data.getInt(MASK);
        buffer = data.contains(BUFFER, 7) ? BoundaryBufferState.read(JsonParser.parseString(
            new String(data.getByteArray(BUFFER), StandardCharsets.UTF_8)).getAsJsonObject()) : null;
        incoming = data.contains(INCOMING, 7) ? BoundaryBufferState.read(JsonParser.parseString(
            new String(data.getByteArray(INCOMING), StandardCharsets.UTF_8)).getAsJsonObject())
            : buffer == null ? null : new BoundaryBufferState(buffer.endpoint(), SLOTS, SLOT_LIMIT, TANK_CAPACITY, ENERGY_CAPACITY);
    }

    @Override protected void saveAdditional(CompoundTag data) {
        super.saveAdditional(data);
        if (buffer != null) {
            data.putInt(MASK, mask);
            data.putByteArray(BUFFER, buffer.json().toString().getBytes(StandardCharsets.UTF_8));
            if (incoming != null) data.putByteArray(INCOMING, incoming.json().toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private boolean active(int capability) {
        if (awaitingDurability || buffer == null || (mask & capability) == 0 || isRemoved()
            || !(level instanceof ServerLevel server) || !server.getServer().isSameThread()
            || !getBlockState().getValue(ZoneProxyBlock.HAS_CAP)) return false;
        var session = BlockBoxWorldStore.session(server);
        return session != null && (session.manifest().state() == BlockBoxManifest.State.UNLOCKING
            || session.manifest().state() == BlockBoxManifest.State.ACTIVE && !getBlockState().getValue(ZoneProxyBlock.DORMANT));
    }

    private boolean acceptsInput(int capability) {
        return active(capability) && BlockBoxWorldStore.session((ServerLevel) level).manifest().state() == BlockBoxManifest.State.ACTIVE;
    }

    @Override public <T> LazyOptional<T> getCapability(Capability<T> capability, Direction face) {
        if (capability == BoxPlatform.items()) return active(ProxyBlockFlags.CAP_ITEM) ? items.cast() : LazyOptional.empty();
        if (capability == BoxPlatform.fluids()) return active(ProxyBlockFlags.CAP_FLUID) ? fluids.cast() : LazyOptional.empty();
        if (capability == BoxPlatform.energy()) return active(ProxyBlockFlags.CAP_ENERGY) ? energy.cast() : LazyOptional.empty();
        return super.getCapability(capability, face);
    }

    @Override public void invalidateCaps() {
        super.invalidateCaps();
        items.invalidate();
        fluids.invalidate();
        energy.invalidate();
    }

    @Override public void reviveCaps() {
        super.reviveCaps();
        items = LazyOptional.of(Items::new);
        fluids = LazyOptional.of(Fluids::new);
        energy = LazyOptional.of(Energy::new);
    }

    private int apply(BoundaryBufferState.Mutation result, boolean simulate, boolean credit) {
        if (!simulate && result.amount() != 0) {
            if (credit) incoming = result.state();
            else buffer = result.state();
            setChanged();
            if (level instanceof ServerLevel server) {
                var session = BlockBoxWorldStore.session(server);
                if (session != null) session.capabilityChanged(worldPosition);
            }
        }
        return (int) result.amount();
    }

    Resource outgoing(BoundaryTransferLedger.Kind kind) {
        if (!active(cap(kind)) || !acceptsInput(cap(kind))) return null;
        return switch (kind) {
            case ITEM -> buffer.items().stream().filter(item -> item.amount() > 0)
                .map(item -> new Resource(kind, item.id(), Math.min(8, item.amount()), item.nbt())).findFirst().orElse(null);
            case FLUID -> {
                var tank = buffer.fluid();
                yield tank.amount() == 0 ? null : new Resource(kind, tank.fluidId(), Math.min(250, tank.amount()), tank.nbt());
            }
            case ENERGY -> buffer.energy().stored() == 0 ? null : Resource.energy(Math.min(256, buffer.energy().stored()));
        };
    }

    private static int cap(BoundaryTransferLedger.Kind kind) {
        return switch (kind) {
            case ITEM -> ProxyBlockFlags.CAP_ITEM;
            case FLUID -> ProxyBlockFlags.CAP_FLUID;
            case ENERGY -> ProxyBlockFlags.CAP_ENERGY;
        };
    }

    private void request(BoundaryTransferLedger.Kind kind) {
        if (!acceptsInput(cap(kind))) return;
        var session = BlockBoxWorldStore.session((ServerLevel) level);
        boolean room = switch (kind) {
            case ITEM -> incoming.items().stream().anyMatch(item -> item.amount() == 0);
            case FLUID -> incoming.fluid().amount() < TANK_CAPACITY / 2;
            case ENERGY -> incoming.energy().stored() < ENERGY_CAPACITY / 2;
        };
        if (room) session.capabilityDemand(worldPosition, kind);
    }

    private boolean withdrawalOnly(int capability) { return !acceptsInput(capability); }

    private final class Items implements IItemHandler {
        private static final int CAP = ProxyBlockFlags.CAP_ITEM;
        @Override public int getSlots() { return SLOTS; }
        @Override public int getSlotLimit(int slot) { return SLOT_LIMIT; }
        @Override public boolean isItemValid(int slot, ItemStack stack) { return slot >= 0 && slot < SLOTS && !stack.isEmpty(); }

        @Override public ItemStack getStackInSlot(int slot) {
            if (!active(CAP) || slot < 0 || slot >= SLOTS) return ItemStack.EMPTY;
            request(BoundaryTransferLedger.Kind.ITEM);
            var item = incoming.items().get(slot);
            if (item.amount() == 0 && withdrawalOnly(CAP)) item = buffer.items().get(slot);
            return BoxCapabilities.item(item.id(), item.nbt(), item.amount());
        }

        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!acceptsInput(CAP) || !isItemValid(slot, stack)) return stack;
            int room = Math.min(SLOT_LIMIT, stack.getMaxStackSize()) - (int) buffer.items().get(slot).amount();
            if (room <= 0) return stack;
            int inserted;
            try {
                inserted = apply(buffer.insertItem(slot, BoxCapabilities.resource(stack, Math.min(room, stack.getCount()))), simulate, false);
            } catch (IllegalArgumentException invalid) {
                return stack;
            }
            if (inserted == stack.getCount()) return ItemStack.EMPTY;
            var remainder = stack.copy();
            remainder.shrink(inserted);
            return remainder;
        }

        @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
            var item = getStackInSlot(slot);
            if (item.isEmpty() || amount <= 0) return ItemStack.EMPTY;
            boolean credit = incoming.items().get(slot).amount() != 0;
            item.setCount(apply(checkpoint(credit).extractItem(slot, BoxCapabilities.resource(item, Math.min(amount, item.getMaxStackSize()))),
                simulate, credit));
            return item.isEmpty() ? ItemStack.EMPTY : item;
        }
    }

    private final class Fluids implements IFluidHandler {
        private static final int CAP = ProxyBlockFlags.CAP_FLUID;
        @Override public int getTanks() { return 1; }
        @Override public int getTankCapacity(int tank) { return tank == 0 ? TANK_CAPACITY : 0; }
        @Override public boolean isFluidValid(int tank, FluidStack stack) { return tank == 0 && !stack.isEmpty(); }

        @Override public FluidStack getFluidInTank(int tank) {
            if (!active(CAP) || tank != 0) return FluidStack.EMPTY;
            request(BoundaryTransferLedger.Kind.FLUID);
            var fluid = incoming.fluid();
            if (fluid.amount() == 0 && withdrawalOnly(CAP)) fluid = buffer.fluid();
            return BoxCapabilities.fluid(fluid.fluidId(), fluid.nbt(), fluid.amount());
        }

        @Override public int fill(FluidStack stack, FluidAction action) {
            if (!acceptsInput(CAP) || stack.isEmpty()) return 0;
            try { return apply(buffer.insert(BoxCapabilities.resource(stack, stack.getAmount())), action.simulate(), false); }
            catch (IllegalArgumentException invalid) { return 0; }
        }

        @Override public FluidStack drain(FluidStack stack, FluidAction action) {
            if (!active(CAP) || stack.isEmpty()) return FluidStack.EMPTY;
            var existing = getFluidInTank(0);
            if (existing.isEmpty() || !existing.isFluidEqual(stack)) return FluidStack.EMPTY;
            var result = existing.copy();
            boolean credit = incoming.fluid().amount() != 0;
            result.setAmount(apply(checkpoint(credit).extract(BoxCapabilities.resource(existing, stack.getAmount())), action.simulate(), credit));
            return result.isEmpty() ? FluidStack.EMPTY : result;
        }

        @Override public FluidStack drain(int amount, FluidAction action) {
            var result = getFluidInTank(0);
            if (result.isEmpty() || amount <= 0) return FluidStack.EMPTY;
            result.setAmount(Math.min(amount, result.getAmount()));
            return drain(result, action);
        }
    }

    private final class Energy implements IEnergyStorage {
        private static final int CAP = ProxyBlockFlags.CAP_ENERGY;
        @Override public int receiveEnergy(int amount, boolean simulate) {
            return amount > 0 && acceptsInput(CAP) ? apply(buffer.insert(Resource.energy(amount)), simulate, false) : 0;
        }
        @Override public int extractEnergy(int amount, boolean simulate) {
            if (amount <= 0 || !active(CAP)) return 0;
            request(BoundaryTransferLedger.Kind.ENERGY);
            boolean credit = incoming.energy().stored() != 0 || !withdrawalOnly(CAP);
            return apply(checkpoint(credit).extract(Resource.energy(amount)), simulate, credit);
        }
        @Override public int getEnergyStored() {
            if (!active(CAP)) return 0;
            request(BoundaryTransferLedger.Kind.ENERGY);
            return (int) (incoming.energy().stored() + (withdrawalOnly(CAP) ? buffer.energy().stored() : 0));
        }
        @Override public int getMaxEnergyStored() { return ENERGY_CAPACITY; }
        @Override public boolean canExtract() { return active(CAP); }
        @Override public boolean canReceive() { return acceptsInput(CAP); }
    }
}
