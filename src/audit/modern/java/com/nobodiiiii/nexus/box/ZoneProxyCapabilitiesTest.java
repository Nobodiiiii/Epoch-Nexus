package com.nobodiiiii.nexus.box;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.material.Fluids;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoxWire.Stock;
import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import java.util.UUID;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.items.ItemStackHandler;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.List;

import static net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.EXECUTE;
import static net.minecraftforge.fluids.capability.IFluidHandler.FluidAction.SIMULATE;

/** Exercise the Forge handlers without starting either integrated server. */
public final class ZoneProxyCapabilitiesTest {
    private static final class Proxy extends ZoneProxyBlockEntity {
        boolean live = true, advertised, writable = true;
        long tick;
        final ItemStackHandler local = new ItemStackHandler(4);

        Proxy(ZoneProxyBlock block) {
            super(BlockPos.ZERO, block.defaultBlockState());
            bind("main", ProxyBlockFlags.CAP_ITEM | ProxyBlockFlags.CAP_FLUID | ProxyBlockFlags.CAP_ENERGY);
        }

        @Override boolean active(int capability) { return (capabilityMask() & capability) != 0; }
        @Override boolean acceptsInput(int capability) { return live && active(capability); }
        @Override long now() { return tick; }
        @Override Stock stock(Kind kind, int face) {
            if (!advertised) return null;
            Resource sample = switch (kind) {
                case ITEM -> new Resource(kind, "minecraft:stone", 32, "");
                case FLUID -> new Resource(kind, "minecraft:water", 500, "");
                case ENERGY -> Resource.energy(1000);
            };
            return new Stock(1, 0, kind, face, true, writable, List.of(sample));
        }
    }

    public static void verify(ZoneProxyBlock block) {
        verifyRevival();
        verifyVirtual(block);
        verifyQueries();
        verifyBulk(block);
        verifyPull(block);
        var proxy = new Proxy(block);
        IItemHandler items = proxy.port(-1);
        IFluidHandler fluids = proxy.port(-1);
        IEnergyStorage energy = proxy.port(-1);
        var water = new FluidStack(Fluids.WATER, 50);
        var empty = proxy.checkpoint(true);
        var stock = empty.insert(new Resource(Kind.ITEM, "minecraft:stone", 88, "")).state()
            .insert(new Resource(Kind.FLUID, "minecraft:water", 100, "")).state()
            .insert(Resource.energy(100)).state();
        for (var state : List.of(empty, stock)) {
            proxy.installCheckpoint(true, state);
            for (int i = 0; i < 64; i++) {
                for (int slot = 0; slot < items.getSlots(); slot++) {
                    if (items.getStackInSlot(slot).getCount() != state.items().get(slot).amount())
                        throw new AssertionError("代理库存读取错误");
                    items.extractItem(slot, 1, true);
                }
                fluids.getFluidInTank(0);
                fluids.drain(50, SIMULATE);
                fluids.drain(water, SIMULATE);
                energy.getEnergyStored();
                energy.extractEnergy(50, true);
            }
            items.extractItem(-1, 1, false);
            items.extractItem(items.getSlots(), 1, false);
            items.extractItem(0, 0, false);
            fluids.drain(0, EXECUTE);
            energy.extractEnergy(0, false);
            if (proxy.checkpoint(true) != state || proxy.checkpoint(false).hasCustody())
                throw new AssertionError("读取、模拟和无效提取不得触发转运或改动缓冲");
        }
        items.extractItem(3, 1, false);
        if (items.extractItem(0, 68, false).getCount() != 68 || items.getStackInSlot(0).getCount() != 20
            || fluids.drain(water, EXECUTE).getAmount() != 50 || energy.extractEnergy(25, false) != 25
            || proxy.checkpoint(false).hasCustody()) throw new AssertionError("提取已有库存不得额外取货");

        proxy.installCheckpoint(true, empty);
        proxy.advertised = true;
        for (boolean live : new boolean[]{false, true}) {
            proxy.live = live;
            items.extractItem(0, 1, false);
            fluids.drain(50, EXECUTE);
            fluids.drain(water, EXECUTE);
            energy.extractEnergy(50, false);
            if (proxy.hasCustody()) throw new AssertionError("未获准的提取不得触发备货");
        }
    }

    private static void verifyRevival() {
        var leases=new PortGenerations();
        var storage=new ItemStackHandler(1);
        var first=net.minecraftforge.common.util.LazyOptional.of(() -> storage);
        var revived=net.minecraftforge.common.util.LazyOptional.of(() -> storage);
        var face=PortGenerations.Handler.watched(first.orElse(null),first,token -> token.isPresent());
        var next=PortGenerations.Handler.watched(revived.orElse(null),revived,token -> token.isPresent());
        long id=leases.observe(0,storage,1);
        check(leases.bind(0,id,-1,Kind.ITEM,face),"First Forge provider refused");
        first.invalidate();
        check(!leases.permits(0,id,storage,-1,Kind.ITEM) && !leases.bind(0,id,-1,Kind.ITEM,next),
            "Invalidated Forge optional retained authority for a re-exposed handler");
        long newId=leases.observe(0,storage,1);
        check(newId!=id && leases.bind(0,newId,-1,Kind.ITEM,next),"Revived Forge optional not admitted");
    }

    private static void verifyQueries() {
        var part = new PortableItem(new ItemIdentity("fixture:never_registered","{tag:{private:7s}}"),
            1,null,"1.21.1-"+"a".repeat(64),16);
        var sample = Resource.item(part,3);
        var missing = ItemResources.stack(sample);
        check(missing.is(Nexus.UNAVAILABLE_ITEM.get()) && missing.getCount()==3 && missing.getMaxStackSize()==16
            && NativeMethods.represents(sample) && sample.equals(ItemResources.capture(missing)),
            "unavailable item keeps its original resource, limit and appearance");
        var realStone = new ItemStack(Nexus.UNAVAILABLE_ITEM.get(),19);
        var envelope = realStone.getOrCreateTag();
        envelope.putInt("NexusItemFormat",1);
        envelope.putString("NexusOriginalId","minecraft:stone");
        envelope.putString("NexusUnavailableItem","{id:\"minecraft:stone\"}");
        var restored=ItemResources.stack(ItemResources.capture(realStone));
        check(restored.getItem()==Items.STONE && restored.getCount()==19,
            "an incoming envelope is restored only in the native view");
        var mismatch = new PortableItem(new ItemIdentity("minecraft:stone",""),1,null,"",1);
        check(!NativeMethods.represents(Resource.item(mismatch,1)),"Mismatched limits were admitted");
        var views = new StockQueries();
        var queries = new ArrayList<Stock>();
        for (int i = 0; i < 100; i++) views.read(0, Kind.ITEM, 2, 1);
        views.send(1, batch -> queries.addAll(batch.values()));
        check(queries.size() == 1, "combine repeated reads");
        var query = queries.get(0);
        var real = new ItemStackHandler(9);
        real.setStackInSlot(6, new ItemStack(Items.STONE, 32));
        var reply = BoxCapabilities.answer(query, real);
        check(real.getStackInSlot(6).getCount() == 32 && reply.samples().get(0).amount() == 32, "query without debit");
        views.receive(reply, 2);
        check(views.read(0, Kind.ITEM, 2, 4) == reply && views.read(0, Kind.ITEM, 3, 4) == null, "face-scoped reply");
        views.invalidate(0, Kind.ITEM);
        views.receive(reply, 5);
        check(views.read(0, Kind.ITEM, 2, 6) == null, "delayed reply after invalidation");
        views.send(6, batch -> queries.addAll(batch.values()));
        views.receive(reply, 7);
        check(views.read(0, Kind.ITEM, 2, 8) == null, "old query id");
        views.receive(BoxCapabilities.answer(queries.get(1), real), 9);
        check(views.read(0, Kind.ITEM, 2, 35) == null, "expiry");
        views.clear();
        queries.clear();
        for (int tick = 0; tick < 20; tick += 4) {
            for (int pos = 0; pos < 160; pos++) views.read(pos, Kind.ITEM, 2, tick);
            views.send(tick, ignored -> false);
            views.send(tick, batch -> queries.addAll(batch.values()));
        }
        check(queries.size() == 160 && queries.stream().map(Stock::position).distinct().count() == 160,
            "backpressure and hot refreshes do not starve later connections");
    }

    private static void verifyVirtual(ZoneProxyBlock block) {
        var lease = new com.nobodiiiii.nexus.NativePortFixture();
        var proxy = new ZoneProxyBlockEntity(BlockPos.ZERO,block.defaultBlockState());
        proxy.virtual(lease,null);
        // Standalone JVMs have no ModLauncher transformation for CapabilityToken. Exercise the
        // actual LazyOptional handlers and repeat the denied-face checks through their methods.
        var allowed = proxy.port(2).items;
        check(allowed.isPresent() && proxy.port(-1).getStackInSlot(0).isEmpty()
            && proxy.port(0).getStackInSlot(0).isEmpty(),"direction filtering");
        IItemHandler items = allowed.orElseThrow(AssertionError::new);
        IFluidHandler fluid = proxy.port(0).fluids.orElseThrow(AssertionError::new);
        IEnergyStorage energy = proxy.port(5).energy.orElseThrow(AssertionError::new);
        var preview = items.getStackInSlot(0);
        check(preview.getCount()==7 && fluid.getFluidInTank(0).getAmount()==150 && energy.getEnergyStored()==90,
            "virtual stock preview");
        check(items.extractItem(0,7,true).isEmpty() && fluid.drain(150,SIMULATE).isEmpty()
            && energy.extractEnergy(90,true)==0 && lease.pulls==0 && lease.changes==0,"simulated debit returned preview");
        lease.writable=false;
        check(items.getStackInSlot(0).getCount()==7 && items.insertItem(0,preview,false)==preview
            && lease.changes==0,"read-only column changed stock");
        lease.writable=true;
        check(items.insertItem(0,preview,true).isEmpty() && lease.changes==0,"simulation changed custody");
        check(items.insertItem(0,preview,false).isEmpty() && lease.changes==1
            && lease.outgoing.items().get(0).amount()==7,"failed virtual commit");
        lease.writable=false;
        check(items.extractItem(0,7,false).getCount()==7 && items.extractItem(0,7,false).isEmpty()
            && lease.changes==2,"provider removal refund");
        lease.open=false;
        proxy.setRemoved();
        check(!allowed.isPresent() && items.getStackInSlot(0).isEmpty() && energy.extractEnergy(10,false)==0
            && items.insertItem(0,preview,false)==preview && lease.changes==2,"stale virtual capability");
        System.out.println("PASS native Forge sided world interfaces, custody and invalidation");
    }

    private static void verifyBulk(ZoneProxyBlock block) {
        var p = new Proxy(block);
        p.advertised = true;
        var port = p.port(1);
        var stack = new ItemStack(Items.STONE, 4096);
        var fluid = new FluidStack(Fluids.WATER, 16000);
        check(port.insertItem(0, stack, true).isEmpty() && port.fill(fluid, SIMULATE) == 16000
            && port.receiveEnergy(1000000, true) == 1000000 && !p.hasCustody(), "bulk simulation");
        check(port.insertItem(0, stack, false).isEmpty() && port.fill(fluid, EXECUTE) == 16000
            && port.receiveEnergy(1000000, false) == 1000000, "bulk admission");
        var item = p.outgoing(Kind.ITEM, false);
        check(item.amount() == 4096 && p.outgoing(Kind.FLUID, false).amount() == 16000
            && p.outgoing(Kind.ENERGY, false).amount() == 1000000, "bulk dispatch");
        var first = new ItemStackHandler(32);
        var second = new ItemStackHandler(32);
        var combined = new net.minecraftforge.items.wrapper.CombinedInvWrapper(first, second);
        check(BlockBoxNativePort.move(combined, item, 4096, true, false) == 4096, "combined inventory insertion");
        var query = new Stock(1, 0, Kind.ITEM, 1, false, false, List.of());
        var answer = BoxCapabilities.answer(query, combined);
        check(answer.writable() && answer.samples().equals(List.of(item)), "aggregate stack counts across native slots");
        check(BlockBoxNativePort.move(combined, item, 20, false, false) == 20
            && BlockBoxNativePort.move(combined, item, 4096, true, false) == 20
            && BlockBoxNativePort.move(combined, item, 4096, true, false) == 0, "partial insertion and refusal");
        check(BlockBoxNativePort.move(combined, item, 4096, false, false) == 4096, "bulk extraction");
        check(port.receiveEnergy(Integer.MAX_VALUE, false) == Integer.MAX_VALUE - 1000000
            && port.receiveEnergy(1, false) == 0, "saturating energy capacity");
        System.out.println("PASS bulk Forge item, fluid, energy and combined inventory partial insert");
    }

    private static void verifyPull(ZoneProxyBlock block) {
        Proxy p = new Proxy(block);
        p.advertised = true;
        var side = p.port(2);
        var unsided = p.port(-1);
        p.local.setStackInSlot(0, new ItemStack(Items.STONE, 32));
        for (int i = 0; i < 32; i++, p.tick++) {
            var view = side.getStackInSlot(0);
            check(view.getCount() == 32, "remote inventory preview");
            view.setCount(1);
            check(side.extractItem(0, 8, true).isEmpty(), "unbacked simulation");
            check(side.getFluidInTank(0).getAmount() == 500 && side.drain(100, SIMULATE).isEmpty(), "fluid preview");
            check(side.getEnergyStored() == 1000 && side.extractEnergy(256, true) == 0, "energy preview");
        }
        for (int i = 0; i < 8; i++, p.tick++) unsided.extractItem(0, 8, true);
        for (int i = 0; i < 8; i++) side.extractItem(0, 8, true);
        check(!p.hasCustody(), "polling must not request stock");
        p.tick++;
        check(side.extractItem(0,8,true).isEmpty() && !p.hasCustody(),"repeated simulations created stock");
        var stock = ItemResources.capture(new ItemStack(Items.STONE,8));
        var query = PortCall.Query.move(Kind.ITEM,2,0,8,null,false,true);
        for (int i=0;i<32;i++) check(NativeMethods.dispatch(p.local,query).resource().equals(stock)
            && p.local.getStackInSlot(0).getCount()==32, "native simulation must leave stock untouched");
        check(BlockBoxNativePort.move(p.local, stock, 8, false, true) == 8 && p.local.getStackInSlot(0).getCount() == 32,
            "native test extract");
        check(BlockBoxNativePort.move(p.local, stock, 8, false, false) == 8, "native debit");
        var source = new Endpoint("peer", 0, 0, 0);
        var tx = new Transfer(UUID.randomUUID(), UUID.randomUUID(), 0, 1, source, p.checkpoint(true).endpoint(), stock, 2, false);
        var proof = new Receipt(tx, ReceiptState.DEBITED);
        var credit = p.checkpoint(true).credit(proof);
        p.received(tx);
        p.installCheckpoint(true, credit.state());
        check(!p.canCredit(tx) && p.checkpoint(true).credit(proof).state() == credit.state(), "single durable credit");
        check(p.port(3).extractItem(0, 8, false).isEmpty(), "no cross-face withdrawal");
        check(side.extractItem(0, 8, true).getCount() == 8 && side.extractItem(0, 3, false).getCount() == 3,
            "simulation backed by a real credit");
        var data = new net.minecraft.nbt.CompoundTag();
        p.saveAdditional(data);
        var reopened = new Proxy(block);
        reopened.load(data);
        check(!reopened.returnDue(Kind.ITEM, p.tick + 99) && reopened.returnDue(Kind.ITEM, p.tick + 100)
            && reopened.route(Kind.ITEM, true) == 2, "return deadline and side survive reload");
        var remainder = reopened.outgoing(Kind.ITEM, true);
        check(remainder.amount() == 5, "only return unused stock");
        var refund = new Transfer(UUID.randomUUID(), tx.zoneId(), 0, 1, tx.target(), source, remainder, 2, true);
        reopened.tick = p.tick + 99;
        check(!reopened.canDebit(refund), "a stale return cannot withdraw a renewed lease");
        reopened.tick++;
        check(reopened.canDebit(refund), "return can only debit the original face after expiry");
        var reserved = reopened.checkpoint(true).debit(refund).state();
        reopened.installCheckpoint(true, reserved);
        check(reopened.port(2).extractItem(0, 1, false).isEmpty(), "cannot spend an outstanding refund");
        check(reserved.finish(new Receipt(refund, ReceiptState.REJECTED)).state().items().get(0).amount() == 5,
            "failed return preserves custody");
        check(BlockBoxNativePort.move(p.local, remainder, 5, true, false) == 5, "native return");
        reopened.installCheckpoint(true, reserved.finish(new Receipt(refund, ReceiptState.CREDITED)).state());
        check(!reopened.hasCustody() && p.local.getStackInSlot(0).getCount() + 3 == 32, "conservation after return");
        var previous=p.checkpoint(true);
        side.drain(350, SIMULATE);
        side.extractEnergy(900, true);
        p.tick++;
        side.drain(350, SIMULATE);
        check(p.checkpoint(true)==previous && !previous.holds(Kind.FLUID), "fluid simulation triggered staging");
        side.extractEnergy(900, true);
        check(p.checkpoint(true)==previous && !previous.holds(Kind.ENERGY), "energy simulation triggered staging");
        p.writable = false;
        check(side.insertItem(0, new ItemStack(Items.STONE), false).getCount() == 1, "read-only destination");
        side.extractEnergy(900, false);
        check(p.checkpoint(true)==previous && !previous.holds(Kind.ENERGY), "read-only source");
        p.writable = true;
        check(side.insertItem(0, new ItemStack(Items.STONE), false).isEmpty() && p.route(Kind.ITEM, false) == 2, "push route");
        check(!p.port(1).insertItem(1, new ItemStack(Items.STONE), false).isEmpty(), "no cross-face mixing");
        System.out.println("PASS read-only stock, no speculative transfer, exact credit and isolated return");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
