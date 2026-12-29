package com.nobodiiiii.nexus.box;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import com.nobodiiiii.nexus.box.BoxWire.Stock;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fluids.FluidStack;
import java.nio.charset.StandardCharsets;

/** Local capability bindings shared by persistent boundary blocks and ephemeral world views. */
public class ZoneProxyBlockEntity extends ProxyBindings implements BlockBoxAutomation.Proxy {
    public static final int SLOTS = Stock.SLOTS, SLOT_LIMIT = Integer.MAX_VALUE, TANK_CAPACITY = Integer.MAX_VALUE, ENERGY_CAPACITY = Integer.MAX_VALUE;
    private static final String BUFFER = "NexusBoundaryBuffer";
    private static final String INCOMING = "NexusBoundaryIncoming";
    private static final String MASK = "NexusBoundaryMask";
    private BoundaryBufferState buffer, incoming;
    private VirtualPorts.Lease lease;
    private int mask;
    private static final String ROUTES = "NexusBoundaryRoutes", EXPIRY = "NexusBoundaryExpiry";
    private static final Kind[] RESOURCES = Kind.values();
    private static final int KINDS = RESOURCES.length, IDLE_TICKS = 100;
    // Zero identifies a pre-existing, unbound buffer. -1 (unsided) and 0..5 encode as 1..7.
    private final int[] routes = new int[KINDS * 2];
    private final long[] expiry = new long[KINDS];
    private final Port[] ports = new Port[7];
    public ZoneProxyBlockEntity(BlockPos pos, BlockState state) { super(pos, state); }

    void virtual(VirtualPorts.Lease handle, PortStorage.Balance saved) {
        lease = handle;
        if (saved != null) {
            buffer = saved.outgoing().proxyCapacity();
            incoming = saved.incoming().proxyCapacity();
            System.arraycopy(saved.routes(),0,routes,0,routes.length);
            System.arraycopy(saved.expiry(),0,expiry,0,expiry.length);
        }
        bind(handle.instance(),TerrainCell.mask(handle.ports()));
    }

    private void checkpointChanged() {
        if (lease == null) setChanged();
        else lease.changed(buffer,incoming,routes,expiry);
    }

    void bind(String instance, int capabilities) {
        var endpoint = new Endpoint(instance, worldPosition.getX(), worldPosition.getY(), worldPosition.getZ());
        if (buffer == null) buffer = BoundaryBufferState.proxy(endpoint);
        else if (!buffer.endpoint().equals(endpoint)) throw new IllegalStateException("代理缓存端点与原生位置不符");
        if (incoming == null) incoming = BoundaryBufferState.proxy(endpoint);
        int previous = mask;
        mask = capabilities;
        if (previous != mask) {
            changedPorts();
            if (lease == null) setChanged();
        }
    }

    BoundaryBufferState checkpoint(boolean credit) { return credit ? incoming : buffer; }
    int capabilityMask() { return mask; }
    boolean hasCustody() { return buffer != null && buffer.hasCustody() || incoming != null && incoming.hasCustody(); }
    boolean wouldDiscard(int newMask) { return (mask & ~newMask) != 0 && hasCustody(); }

    void installCheckpoint(boolean credit, BoundaryBufferState state) {
        if (buffer == null || !buffer.endpoint().equals(state.endpoint()))
            throw new IllegalArgumentException("代理检查点与端点不符");
        if (credit) incoming = state;
        else buffer = state;
        checkpointChanged();
    }

    @Override void readBuffer(CompoundTag data) {
        mask = data.getInt(MASK);
        var saved = data.getIntArray(ROUTES);
        var until = data.getLongArray(EXPIRY);
        for (int i = 0; i < routes.length; i++)
            routes[i] = i < saved.length && saved[i] >= 1 && saved[i] <= 7 ? saved[i] : 0;
        for (int i = 0; i < expiry.length; i++) expiry[i] = i < until.length ? until[i] : 0;
        buffer = data.contains(BUFFER, 7) ? BoundaryBufferState.read(JsonParser.parseString(
            new String(data.getByteArray(BUFFER), StandardCharsets.UTF_8)).getAsJsonObject()).reservationsOnly().proxyCapacity() : null;
        incoming = data.contains(INCOMING, 7) ? BoundaryBufferState.read(JsonParser.parseString(
            new String(data.getByteArray(INCOMING), StandardCharsets.UTF_8)).getAsJsonObject()).reservationsOnly().proxyCapacity()
            : buffer == null ? null : BoundaryBufferState.proxy(buffer.endpoint());
    }

    @Override void writeBuffer(CompoundTag data) {
        if (buffer != null) {
            data.putInt(MASK, mask);
            data.putIntArray(ROUTES, routes.clone());
            data.putLongArray(EXPIRY, expiry.clone());
            data.putByteArray(BUFFER, buffer.json().toString().getBytes(StandardCharsets.UTF_8));
            if (incoming != null) data.putByteArray(INCOMING, incoming.json().toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    boolean active(int capability) {
        if (buffer==null || isRemoved()) return false;
        if (lease!=null) return (TerrainCell.mask(lease.ports()) & capability)!=0 && lease.active();
        if ((mask & capability)==0) return false;
        if (!(level instanceof ServerLevel server) || !server.getServer().isSameThread()
            || !getBlockState().getValue(ZoneProxyBlock.HAS_CAP)) return false;
        var session = BlockBoxWorldStore.session(server);
        return session != null && (session.manifest().state() == BlockBoxManifest.State.UNLOCKING
            || session.live() && !getBlockState().getValue(ZoneProxyBlock.DORMANT)
            || hasCustody() && session.canSettleTransfers());
    }

    private boolean retaining() {
        if (lease != null || !(level instanceof ServerLevel server)) return false;
        var session = BlockBoxWorldStore.session(server);
        return session != null && session.proxySync().sections().retaining(worldPosition.asLong());
    }

    boolean acceptsInput(int capability) {
        if ((ProxyBlockFlags.ENABLED_PORTS & capability) == 0) return false;
        if (lease != null) return active(capability) && lease.writable();
        // A removed owner can no longer accept deliveries. Existing stock remains extractable.
        return active(capability) && !getBlockState().getValue(ZoneProxyBlock.DORMANT)
            && BlockBoxWorldStore.session((ServerLevel) level).live() && !retaining();
    }

    @Override boolean virtual() { return lease != null; }

    boolean lookup(int face,int capability) {
        return (lease==null || lease.lookup(face,capability,false)) && exposes(face,capability);
    }

    @Override boolean exposes(int face, int capability) {
        if (!active(capability) || lease != null && !lease.exposes(face,capability)) return false;
        if ((ProxyBlockFlags.ENABLED_PORTS & capability) != 0) return true;
        // A disabled resource can only be reclaimed from its original local face.
        Kind kind = RESOURCES[Integer.numberOfTrailingZeros(capability)];
        boolean credit = incoming.holds(kind);
        return (credit || buffer.holds(kind)) && route(kind,credit) == face;
    }

    @Override Port port(int face) {
        var port = ports[face + 1];
        if (port == null) ports[face + 1] = port = new Port(face);
        return port;
    }

    @Override void clearPorts() {
        for (int i = 0; i < ports.length; i++) {
            var port = ports[i];
            if (port == null) continue;
            ports[i] = null;
            port.invalidate();
        }
    }

    long now() { return lease == null ? level.getGameTime() : lease.gameTime(); }

    Stock stock(Kind kind, int face) {
        if (lease != null) return lease.stock(kind,face);
        return BlockBoxWorldStore.session((ServerLevel) level).stock(worldPosition, kind, face);
    }

    private static int routeIndex(Kind kind, boolean credit) { return kind.ordinal() + (credit ? KINDS : 0); }

    @Override public int route(Kind kind, boolean credit) { return Math.max(-1, routes[routeIndex(kind, credit)] - 2); }

    boolean canCredit(Transfer tx) {
        Kind kind = tx.resource().kind();
        return !tx.returning() && (mask & cap(kind)) != 0 && !incoming.holds(kind) && !retaining()
            && (lease == null || lease.writable() && lease.exposes(tx.face(),cap(kind)));
    }

    boolean canDebit(Transfer tx) {
        Kind kind = tx.resource().kind();
        return route(kind, tx.returning()) == tx.face() && (!tx.returning() || returnDue(kind, now()));
    }

    void received(Transfer tx) {
        Kind kind = tx.resource().kind();
        routes[routeIndex(kind, true)] = tx.face() + 2;
        expiry[kind.ordinal()] = now() + IDLE_TICKS;
    }

    @Override public boolean leased(Kind kind) { return routes[routeIndex(kind, true)] != 0 && incoming.holds(kind); }

    @Override public boolean returnDue(Kind kind, long time) {
        return leased(kind) && (time >= expiry[kind.ordinal()] || expiry[kind.ordinal()] > time + IDLE_TICKS);
    }

    @Override public Resource outgoing(Kind kind, boolean returning) {
        if (!acceptsInput(cap(kind))) return null;
        var source = checkpoint(returning);
        return TransferActions.outgoing(source, kind);
    }

    private static int cap(Kind kind) {
        return switch (kind) {
            case ITEM -> ProxyBlockFlags.CAP_ITEM;
            case FLUID -> ProxyBlockFlags.CAP_FLUID;
            case ENERGY -> ProxyBlockFlags.CAP_ENERGY;
        };
    }

    final class Port extends NativePort {
        final int face;

        Port(int face) { this.face = face; }

        private boolean available(Kind kind) {
            return ports[face + 1] == this && exposes(face,cap(kind));
        }

        private boolean matches(Kind kind, boolean credit) {
            int encoded = routes[routeIndex(kind, credit)];
            return encoded == 0 || encoded == face + 2;
        }

        private boolean accepts(Kind kind) {
            if (!available(kind) || !acceptsInput(cap(kind)) || buffer.holds(kind) && !matches(kind, false)) return false;
            Stock result = stock(kind, face);
            return result != null && result.writable();
        }

        private BoundaryBufferState visible(Kind kind) {
            if (!available(kind)) return null;
            if (incoming.holds(kind)) return matches(kind, true) ? incoming : null;
            if (buffer.holds(kind) && !acceptsInput(cap(kind)) && matches(kind, false)) return buffer;
            return null;
        }

        private Resource preview(Kind kind, int slot) {
            if (!available(kind) || lease == null && !acceptsInput(cap(kind))) return null;
            Stock result = stock(kind, face);
            return result == null || slot >= result.samples().size() ? null : result.samples().get(slot);
        }

        private Result direct(Query query) {
            if (!available(query.kind())) return Result.ZERO;
            if (!Features.port(query.kind())) return query.requiresInput() ? Result.ZERO : null;
            if (lease!=null) return lease.invoke(query);
            // A physical boundary placeholder can only settle already-owned balances.
            return level instanceof ServerLevel && !hasCustody() && query.method().moves() ? Result.ZERO : null;
        }

        private Result read(Method method,Kind kind,int slot) {
            if (!Query.canEncodeSlot(slot)) return Result.ZERO;
            return direct(Query.inspect(method,kind,face,slot));
        }

        private int number(Method method,Kind kind,int slot,int fallback) {
            var result=read(method,kind,slot);
            return result==null ? fallback : result.value();
        }

        private int apply(Kind kind, BoundaryBufferState source, BoundaryBufferState.Mutation result,
                          boolean simulate, boolean insert) {
            if (!simulate && result.amount() != 0) {
                if (source == incoming) {
                    incoming = result.state();
                    expiry[kind.ordinal()] = now() + IDLE_TICKS;
                } else {
                    buffer = result.state();
                    if (insert) routes[routeIndex(kind, false)] = face + 2;
                }
                checkpointChanged();
                if (lease == null && level instanceof ServerLevel server) {
                    var session = BlockBoxWorldStore.session(server);
                    if (session != null) session.capabilityChanged(worldPosition);
                }
            }
            return (int) result.amount();
        }

        @Override public int getSlots() { return number(Method.SIZE,Kind.ITEM,0,SLOTS); }
        @Override public int getSlotLimit(int slot) { return number(Method.LIMIT,Kind.ITEM,slot,SLOT_LIMIT); }
        @Override public boolean isItemValid(int slot, ItemStack stack) {
            if (!Query.canEncodeSlot(slot) || stack.isEmpty()) return false;
            try {
                var result=direct(new Query(Method.VALID,Kind.ITEM,face,slot,0,ItemResources.capture(stack)));
                return result==null ? slot<SLOTS : result.value()!=0;
            } catch (IllegalArgumentException unsupported) { return false; }
        }

        @Override public ItemStack getStackInSlot(int slot) {
            var result=read(Method.READ,Kind.ITEM,slot);
            if (result!=null) return ItemResources.stack(result.resource());
            if (slot < 0 || slot >= SLOTS) return ItemStack.EMPTY;
            var source = visible(Kind.ITEM);
            if (source != null) {
                var item = source.items().get(slot);
                return ItemResources.stack(item.resource());
            }
            var item = preview(Kind.ITEM, slot);
            return ItemResources.stack(item);
        }

        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!Query.canEncodeSlot(slot) || stack.isEmpty()) return stack;
            int inserted;
            try {
                var value=ItemResources.capture(stack);
                var result = direct(Query.insert(Kind.ITEM, face, slot, stack.getCount(), value, simulate));
                if (result != null) inserted = result.value();
                else {
                    if (slot>=SLOTS || !accepts(Kind.ITEM)) return stack;
                    inserted=apply(Kind.ITEM,buffer,buffer.insertItem(slot,value),simulate,true);
                }
            } catch (IllegalArgumentException invalid) { return stack; }
            if (inserted==0) return stack;
            if (inserted == stack.getCount()) return ItemStack.EMPTY;
            var remainder = stack.copy();
            remainder.shrink(inserted);
            return remainder;
        }

        @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (!Query.canEncodeSlot(slot) || amount <= 0) return ItemStack.EMPTY;
            var result = direct(Query.extract(Kind.ITEM, face, slot, amount, null, simulate));
            if (result!=null) return ItemResources.stack(result.resource());
            if (slot>=SLOTS) return ItemStack.EMPTY;
            var source = visible(Kind.ITEM);
            if (source == null) return ItemStack.EMPTY;
            var held = source.items().get(slot);
            if (held.amount() == 0) return ItemStack.EMPTY;
            var item = ItemResources.stack(held.resource());
            if (item.isEmpty()) return ItemStack.EMPTY;
            var requested = held.resource().withAmount(amount);
            item.setCount(apply(Kind.ITEM, source, source.extractItem(slot, requested), simulate, false));
            return item;
        }

        @Override public int getTanks() { return number(Method.SIZE,Kind.FLUID,0,1); }
        @Override public int getTankCapacity(int tank) { return number(Method.LIMIT,Kind.FLUID,tank,tank==0 ? TANK_CAPACITY : 0); }
        @Override public boolean isFluidValid(int tank, FluidStack stack) {
            if (!Query.canEncodeSlot(tank) || stack.isEmpty()) return false;
            try {
                var result=direct(new Query(Method.VALID,Kind.FLUID,face,tank,0,BoxCapabilities.resource(stack,stack.getAmount())));
                return result==null ? tank==0 : result.value()!=0;
            } catch (IllegalArgumentException unsupported) { return false; }
        }

        private FluidStack fluid(Result result) {
            var resource=result.resource();
            return resource==null ? FluidStack.EMPTY : BoxCapabilities.fluid(resource.id(),resource.nbt(),result.value());
        }

        @Override public FluidStack getFluidInTank(int tank) {
            var result=read(Method.READ,Kind.FLUID,tank);
            if (result!=null) return fluid(result);
            if (tank != 0) return FluidStack.EMPTY;
            var source = visible(Kind.FLUID);
            if (source != null) {
                var fluid = source.fluid();
                return BoxCapabilities.fluid(fluid.fluidId(), fluid.nbt(), fluid.amount());
            }
            var fluid = preview(Kind.FLUID, 0);
            return fluid == null ? FluidStack.EMPTY : BoxCapabilities.fluid(fluid.id(), fluid.nbt(), fluid.amount());
        }

        @Override public int fill(FluidStack stack, FluidAction action) {
            if (stack.isEmpty()) return 0;
            try {
                var value=BoxCapabilities.resource(stack,stack.getAmount());
                var result = direct(Query.insert(Kind.FLUID, face, 0, stack.getAmount(), value, action.simulate()));
                if (result!=null) return result.value();
                return accepts(Kind.FLUID) ? apply(Kind.FLUID,buffer,buffer.insert(value),action.simulate(),true) : 0;
            } catch (IllegalArgumentException invalid) { return 0; }
        }

        @Override public FluidStack drain(FluidStack stack, FluidAction action) {
            if (stack.isEmpty()) return FluidStack.EMPTY;
            return drain(stack.getAmount(), stack, action);
        }

        @Override public FluidStack drain(int amount, FluidAction action) { return drain(amount, null, action); }

        private FluidStack drain(int amount, FluidStack filter, FluidAction action) {
            if (amount <= 0) return FluidStack.EMPTY;
            try {
                var value=filter==null ? null : BoxCapabilities.resource(filter,amount);
                var reply = direct(Query.extract(Kind.FLUID, face, 0, amount, value, action.simulate()));
                if (reply!=null) return fluid(reply);
            } catch (IllegalArgumentException unsupported) { return FluidStack.EMPTY; }
            var source = visible(Kind.FLUID);
            if (source == null) return FluidStack.EMPTY;
            var fluid = source.fluid();
            var result = BoxCapabilities.fluid(fluid.fluidId(), fluid.nbt(), fluid.amount());
            if (result.isEmpty() || filter != null && !result.isFluidEqual(filter)) return FluidStack.EMPTY;
            var requested = new Resource(Kind.FLUID, fluid.fluidId(), amount, fluid.nbt());
            result.setAmount(apply(Kind.FLUID, source, source.extract(requested), action.simulate(), false));
            return result;
        }

        @Override public int receiveEnergy(int amount, boolean simulate) {
            if (amount<=0) return 0;
            var result = direct(Query.insert(Kind.ENERGY, face, 0, amount, Resource.energy(amount), simulate));
            if (result!=null) return result.value();
            return amount > 0 && accepts(Kind.ENERGY)
                ? apply(Kind.ENERGY, buffer, buffer.insert(Resource.energy(amount)), simulate, true) : 0;
        }

        @Override public int extractEnergy(int amount, boolean simulate) {
            if (amount <= 0) return 0;
            var result = direct(Query.extract(Kind.ENERGY, face, 0, amount, Resource.energy(amount), simulate));
            if (result!=null) return result.value();
            var source = visible(Kind.ENERGY);
            if (source == null) return 0;
            return apply(Kind.ENERGY, source, source.extract(Resource.energy(amount)), simulate, false);
        }

        @Override public int getEnergyStored() {
            var result=read(Method.READ,Kind.ENERGY,0);
            if (result!=null) return result.value();
            var source = visible(Kind.ENERGY);
            if (source != null) return (int) source.energy().stored();
            var sample = preview(Kind.ENERGY, 0);
            return sample == null ? 0 : (int) sample.amount();
        }

        @Override public int getMaxEnergyStored() { return number(Method.LIMIT,Kind.ENERGY,0,ENERGY_CAPACITY); }
        @Override public boolean canExtract() { return number(Method.CAN_EXTRACT,Kind.ENERGY,0,1)!=0; }
        @Override public boolean canReceive() {
            var result=read(Method.CAN_INSERT,Kind.ENERGY,0);
            return result==null ? acceptsInput(ProxyBlockFlags.CAP_ENERGY) : result.value()!=0;
        }
    }
}
