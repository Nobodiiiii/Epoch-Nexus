package com.nobodiiiii.nexus;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.fluids.FluidStack;

/** Local custody only. An inbound sample becomes extractable only after the real owner has debited it. */
abstract class LegacyBuffer extends LegacyFluidTile implements BlockBoxAutomation.Proxy {
    static final int SLOTS = BoxWire.Stock.SLOTS, CAPACITY = Integer.MAX_VALUE, ENERGY = Integer.MAX_VALUE;
    private int mask;
    private long pos;
    private LegacyBox box;
    private VirtualPorts.Lease lease;
    private BoundaryBufferState outbound, inbound;
    private final int[] routes = new int[6];
    private final long[] expire = new long[3];

    void bind(LegacyBox value, long at, int caps) {
        box = value;
        bindStorage(value.instance(),at,caps);
    }

    private void bindStorage(String instance, long at, int caps) {
        Endpoint endpoint = new Endpoint(instance, ZoneCells.x(at), ZoneCells.y(at), ZoneCells.z(at));
        if (outbound == null) outbound = BoundaryBufferState.proxy(endpoint);
        if (inbound == null) inbound = BoundaryBufferState.proxy(endpoint);
        if (!endpoint.equals(outbound.endpoint()) || !endpoint.equals(inbound.endpoint())) throw new IllegalStateException("无效的代理缓存位置");
        pos = at;
        if (mask != caps) { mask = caps; if (lease == null) markDirty(); }
    }

    void virtual(VirtualPorts.Lease handle, PortStorage.Balance saved) {
        lease = handle;
        if (saved != null) {
            inbound = saved.incoming().proxyCapacity();
            outbound = saved.outgoing().proxyCapacity();
            System.arraycopy(saved.routes(),0,routes,0,routes.length);
            System.arraycopy(saved.expiry(),0,expire,0,expire.length);
        }
        bindStorage(handle.instance(),handle.position(),com.nobodiiiii.nexus.terrain.TerrainCell.mask(handle.ports()));
    }
    private long time() { return lease == null ? box.gameTime() : lease.gameTime(); }
    boolean virtual() { return lease != null; }
    int mask() { return mask; }
    boolean hasCustody() { return outbound != null && outbound.hasCustody() || inbound != null && inbound.hasCustody(); }
    boolean stable(LegacyBox expected,long at) {
        // bindStorage validates both endpoint identities when attaching the tile.
        return lease==null && !isInvalid() && box==expected && pos==at && inbound!=null && outbound!=null
            && !inbound.reserved() && !outbound.reserved();
    }
    boolean wouldDiscard(int bits) { return (mask & ~bits) != 0 && hasCustody(); }

    void loadBuffer(NBTTagCompound data) {
        mask = data.getInteger("NexusMask");
        if (data.hasKey("NexusOut")) outbound = BoundaryBufferState.read(new JsonParser().parse(data.getString("NexusOut")).getAsJsonObject()).proxyCapacity();
        if (data.hasKey("NexusIn")) inbound = BoundaryBufferState.read(new JsonParser().parse(data.getString("NexusIn")).getAsJsonObject()).proxyCapacity();
        int[] saved = data.getIntArray("NexusRoutes");
        if (saved.length == routes.length) System.arraycopy(saved, 0, routes, 0, routes.length);
    }

    void storeBuffer(NBTTagCompound data) {
        data.setInteger("NexusMask", mask);
        if (outbound != null) data.setString("NexusOut", outbound.json().toString());
        if (inbound != null) data.setString("NexusIn", inbound.json().toString());
        data.setIntArray("NexusRoutes", routes.clone());
    }

    boolean active(Kind kind) {
        if (lease != null) return (com.nobodiiiii.nexus.terrain.TerrainCell.mask(lease.ports()) & 1 << kind.ordinal()) != 0 && lease.active();
        return box != null && Thread.currentThread()==box.owner.thread && box.live() && !box.owner.ended
            && box.owner.box == box && (mask & 1 << kind.ordinal()) != 0;
    }
    boolean lookup(Kind kind,int face,boolean presence) {
        if (lease==null || hasCustody()) return active(kind,face);
        return lease.lookup(face,1<<kind.ordinal(),presence);
    }
    boolean active(Kind kind, int face) {
        if (!active(kind) || face < -1 || face > 5 || lease != null && !lease.exposes(face,1<<kind.ordinal())) return false;
        if (Features.port(kind)) return true;
        boolean credit = inbound.holds(kind);
        return (credit || outbound.holds(kind)) && route(kind,credit) == face;
    }
    // If a provider goes away, only the locally held, unreserved balance can be
    // drained back through the original face. No stale stock sample is extractable.
    private boolean refund(Kind kind) {
        return !inbound.holds(kind) && outbound.holds(kind)
            && (!Features.port(kind) || lease != null && !lease.writable());
    }
    private BoundaryBufferState visible(Kind kind) { return refund(kind) ? outbound : inbound; }
    private boolean usable(Kind kind, int face, boolean input) {
        if (!active(kind,face)) return false;
        if (input && refund(kind)) input = false;
        int selected = route(kind, input);
        return !(input ? inbound : outbound).holds(kind) || selected == face;
    }
    private BoxWire.Stock stock(Kind kind, int face) {
        return !active(kind,face) ? null : lease == null ? box.stock(pos,kind,face) : lease.stock(kind,face);
    }
    private Result direct(Query query) {
        if (!active(query.kind(),query.face())) return Result.ZERO;
        if (!Features.port(query.kind())) return query.requiresInput() ? Result.ZERO : null;
        if (lease!=null) return lease.invoke(query);
        return query.method().moves() && !hasCustody() ? Result.ZERO : null;
    }
    int number(Method method,Kind kind,int face,int slot,int fallback) {
        if (!Query.canEncodeSlot(slot) || face < -1 || face > 5) return 0;
        Result result=direct(Query.inspect(method,kind,face,slot));
        return result==null ? fallback : result.value();
    }
    boolean valid(int slot,int face,Resource resource) {
        if (resource == null || !Query.canEncodeSlot(slot) || face < -1 || face > 5) return false;
        Result result=direct(new Query(Method.VALID,resource.kind(),face,slot,0,resource));
        return result==null ? slot<(resource.kind()==Kind.ITEM ? SLOTS : 1) : result.value()!=0;
    }

    private int mutate(Resource value, int slot, int face, boolean receiving, boolean simulate) {
        if (value == null || !usable(value.kind(), face, !receiving)) return 0;
        if (receiving) {
            if (lease != null && !lease.writable()) return 0;
            BoxWire.Stock offer = stock(value.kind(), face);
            if (offer == null || !offer.writable()) return 0;
        }
        BoundaryBufferState state = receiving ? outbound : visible(value.kind());
        BoundaryBufferState.Mutation change = slot < 0
            ? receiving ? state.insert(value) : state.extract(value)
            : receiving ? state.insertItem(slot, value) : state.extractItem(slot, value);
        if (change.amount() > 0 && !simulate) {
            if (state == outbound) {
                outbound = change.state();
                if (receiving) routes[value.kind().ordinal()] = face + 2;
            } else {
                inbound = change.state();
                if (expire[value.kind().ordinal()] != Long.MIN_VALUE || !inbound.holds(value.kind()))
                    expire[value.kind().ordinal()] = time() + 100;
            }
            changed();
        }
        return (int)change.amount();
    }
    private void changed() {
        if (lease != null) {
            lease.changed(outbound,inbound,routes,expire);
            return;
        }
        markDirty();
        if (box != null) box.capabilityChanged(pos);
    }

    ItemStack peek(int slot, int face) {
        if (slot < 0 || slot >= SLOTS || !usable(Kind.ITEM, face, true)) return LegacyStacks.EMPTY;
        BoundaryBufferState.Stack value = visible(Kind.ITEM).items().get(slot);
        if (value.amount() == 0) return LegacyStacks.EMPTY;
        return LegacyItems.item(value.resource(), (int)value.amount());
    }

    ItemStack preview(int slot, int face) {
        if (!Query.canEncodeSlot(slot) || face < -1 || face > 5) return LegacyStacks.EMPTY;
        Result result=direct(Query.inspect(Method.READ,Kind.ITEM,face,slot));
        if (result!=null) return result.resource()==null ? LegacyStacks.EMPTY : LegacyItems.item(result.resource(),result.value());
        ItemStack held = peek(slot,face);
        if (!LegacyStacks.empty(held) || slot<0 || slot>=SLOTS || !usable(Kind.ITEM,face,true) || visible(Kind.ITEM).holds(Kind.ITEM)) return held;
        BoxWire.Stock stock = stock(Kind.ITEM,face);
        if (stock==null || slot>=stock.samples().size()) return LegacyStacks.EMPTY;
        Resource item = stock.samples().get(slot);
        return LegacyItems.item(item,(int)item.amount());
    }

    ItemStack insert(int slot, int face, ItemStack stack, boolean simulate) {
        if (LegacyStacks.empty(stack) || !Query.canEncodeSlot(slot) || face < -1 || face > 5) return stack;
        int count = LegacyStacks.count(stack);
        Resource resource=LegacyItems.resource(stack,count);
        if (resource==null) return stack;
        Result result = direct(Query.insert(Kind.ITEM, face, slot, count, resource, simulate));
        if (result==null && slot>=SLOTS) return stack;
        int moved=result==null ? mutate(resource,slot,face,true,simulate) : result.value();
        return moved == 0 ? stack : LegacyStacks.copy(stack, count - moved);
    }

    /** The classic IInventory setter cannot return a remainder. Only expose an empty
     * destination if this loaded local chunk can take custody of the entire stack.
     * A smaller actual credit leaves an extractable balance on the original face.
     * It is never auto-forwarded, including after a device replacement or reload. */
    boolean acceptsSetter(int slot,int face,ItemStack stack) {
        if (slot<0 || slot>=SLOTS || LegacyStacks.empty(stack) || lease==null || !lease.machineTick()
            || !lease.writable() || !active(Kind.ITEM,face) || hasCustody()) return false;
        int count=LegacyStacks.count(stack);
        Resource item=LegacyItems.resource(stack,count);
        if (item==null || inbound.insertItem(slot,item).amount()!=count) return false;
        Result probe = direct(Query.insert(Kind.ITEM, face, slot, count, item, true));
        return probe!=null && probe.value()==count;
    }

    void acceptSetter(int slot,int face,ItemStack stack) {
        if (slot<0 || slot>=SLOTS || LegacyStacks.empty(stack) || lease==null || !lease.machineTick()
            || !lease.writable() || !active(Kind.ITEM,face) || hasCustody()) return;
        int count=LegacyStacks.count(stack);
        Resource item=LegacyItems.resource(stack,count);
        if (item==null || inbound.insertItem(slot,item).amount()!=count) return;
        Result result = direct(Query.insert(Kind.ITEM, face, slot, count, item, false));
        int left=count-(result==null ? 0 : result.value());
        if (left==0) return;
        inbound=inbound.insertItem(slot,item.withAmount(left)).state();
        routes[Kind.ITEM.ordinal()+3]=face+2;
        expire[Kind.ITEM.ordinal()]=Long.MIN_VALUE;
        changed();
    }

    ItemStack extract(int slot, int face, int amount, boolean simulate) {
        if (!Query.canEncodeSlot(slot) || amount <= 0 || face < -1 || face > 5) return LegacyStacks.EMPTY;
        Result result = direct(Query.extract(Kind.ITEM, face, slot, amount, null, simulate));
        if (result!=null) return result.resource()==null ? LegacyStacks.EMPTY : LegacyItems.item(result.resource(),result.value());
        if (slot>=SLOTS) return LegacyStacks.EMPTY;
        ItemStack held = peek(slot, face);
        if (LegacyStacks.empty(held)) return LegacyStacks.EMPTY;
        Resource item = visible(Kind.ITEM).items().get(slot).resource();
        int moved = mutate(item.withAmount(Math.min(amount, LegacyStacks.count(held))), slot, face, false, simulate);
        return LegacyStacks.copy(held, moved);
    }

    int fillBuffer(int face, FluidStack stack, boolean execute) {
        if (stack==null || amount(stack)<=0) return 0;
        Resource value=resource(stack,amount(stack));
        if (value==null) return 0;
        Result result = direct(Query.insert(Kind.FLUID, face, 0, amount(stack), value, !execute));
        return result==null ? mutate(value,-1,face,true,!execute) : result.value();
    }
    FluidStack tank(int face) {
        return tank(face,0);
    }
    FluidStack tank(int face,int index) {
        if (!Query.canEncodeSlot(index)) return null;
        Result result=direct(Query.inspect(Method.READ,Kind.FLUID,face,index));
        if (result!=null) return result.resource()==null ? null : fluid(result.resource());
        if (index!=0) return null;
        if (!usable(Kind.FLUID, face, true)) return null;
        BoundaryBufferState.FluidTank state = visible(Kind.FLUID).fluid();
        if (state.amount() == 0) {
            BoxWire.Stock stock = stock(Kind.FLUID,face);
            return stock==null || stock.samples().isEmpty() ? null : fluid(stock.samples().get(0));
        }
        return fluid(new Resource(Kind.FLUID, state.fluidId(), state.amount(), state.nbt()));
    }
    FluidStack drainBuffer(int face, FluidStack requested, int max, boolean execute) {
        if (max<=0) return null;
        Resource filter=requested==null ? null : resource(requested,max);
        if (requested!=null && filter==null) return null;
        Result result = direct(Query.extract(Kind.FLUID, face, 0, max, filter, !execute));
        if (result!=null) return result.resource()==null ? null : fluid(result.resource());
        FluidStack stack = tank(face);
        if (stack == null || requested != null && !stack.isFluidEqual(requested)) return null;
        if (!visible(Kind.FLUID).holds(Kind.FLUID)) return null;
        int moved = mutate(resource(stack, Math.min(max, amount(stack))), -1, face, false, !execute);
        return moved > 0 ? fluid(resource(stack, moved)) : null;
    }

    int energyStored(int face) {
        Result result=direct(Query.inspect(Method.READ,Kind.ENERGY,face,0));
        if (result!=null) return result.value();
        if (!usable(Kind.ENERGY, face, true)) return 0;
        long held = visible(Kind.ENERGY).energy().stored();
        if (held == 0) {
            BoxWire.Stock stock = stock(Kind.ENERGY,face);
            return stock==null || stock.samples().isEmpty() ? 0 : (int)stock.samples().get(0).amount();
        }
        return (int)held;
    }
    int energy(int face, int amount, boolean receiving, boolean simulate) {
        if (amount <= 0) return 0;
        Result result=direct(Query.move(Kind.ENERGY,face,0,amount,Resource.energy(amount),receiving,simulate));
        if (result!=null) return result.value();
        return mutate(Resource.energy(amount), -1, face, receiving, simulate);
    }

    @Override public int route(Kind kind, boolean incoming) { return Math.max(-1, routes[kind.ordinal() + (incoming ? 3 : 0)] - 2); }
    @Override public boolean leased(Kind kind) {
        return inbound != null && inbound.holds(kind) && expire[kind.ordinal()]!=Long.MIN_VALUE;
    }
    @Override public boolean returnDue(Kind kind, long now) {
        return leased(kind) && (now >= expire[kind.ordinal()] || expire[kind.ordinal()] > now + 100);
    }
    @Override public Resource outgoing(Kind kind, boolean returning) {
        return Features.port(kind) && active(kind) && (lease == null || lease.writable())
            ? TransferActions.outgoing(returning ? inbound : outbound, kind) : null;
    }

    Receipt transfer(Transfer tx, Next action, Receipt proof, boolean source) {
        Kind kind = tx.resource().kind();
        boolean toInbox = !source || tx.returning();
        BoundaryBufferState target = toInbox ? inbound : outbound;
        if (target == null || action == Next.DEBIT_SOURCE && (route(kind, toInbox) != tx.face()
            || tx.returning() && !returnDue(kind, time()))) return null;
        boolean canCredit = !tx.returning() && active(kind,tx.face()) && !inbound.holds(kind) && (lease == null || lease.writable());
        int limit = Integer.MAX_VALUE;
        if (kind == Kind.ITEM && action == Next.CREDIT_TARGET) {
            ItemStack item = LegacyItems.item(tx.resource(), 1);
            if (LegacyStacks.empty(item)) canCredit = false;
        }
        BoundaryBufferState.TransferResult result = TransferActions.buffer(target, tx, action, proof, canCredit, limit);
        if (result.receipt() == null) return null;
        if (result.receipt().state() == ReceiptState.CREDITED) {
            routes[kind.ordinal() + 3] = tx.face() + 2;
            expire[kind.ordinal()] = time() + 100;
        }
        if (toInbox) inbound = result.state().reservationsOnly();
        else outbound = result.state().reservationsOnly();
        changed();
        return result.receipt();
    }
}
