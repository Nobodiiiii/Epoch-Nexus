package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.NativePortFixture;
import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.ModernPlatform;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

public final class NeoPortsAudit {
    public static void lifetimes(net.minecraft.server.level.ServerLevel level,PortGenerations devices) {
        var pos = new BlockPos(-17,64,20);
        var inventory = new net.minecraft.world.SimpleContainer(1);
        inventory.setItem(0,new ItemStack(Items.STONE,40));
        var item = BoundaryTransferLedger.Kind.ITEM;
        long at = pos.asLong(), token = devices.observe(at,inventory,1<<3);
        var first = new InvWrapper(inventory);
        assert devices.bind(at,token,0,item,first);
        assert NativeMethods.dispatch(first,PortCall.Query.move(item,0,0,28,null,false,true)).value()==28;
        assert inventory.getItem(0).getCount()==40;
        var second = new InvWrapper(inventory);
        level.invalidateCapabilities(pos.above());
        assert devices.permits(at,token,inventory,0,item) && devices.bind(at,token,0,item,second);
        assert !devices.bind(at,token,1,item,second);
        assert NativeMethods.dispatch(second,PortCall.Query.move(item,0,0,28,null,false,false)).value()==28;
        assert inventory.getItem(0).getCount()==12;
        level.invalidateCapabilities(pos);
        assert !devices.permits(at,token,inventory,0,item) && !devices.bind(at,token,0,item,second);
        long next = devices.observe(at,inventory,1<<3);
        assert next!=token && devices.bind(at,next,0,item,second);
        level.invalidateCapabilities(new net.minecraft.world.level.ChunkPos(pos));
        assert !devices.permits(at,next,inventory,0,item);
        System.out.println("PASS NeoForge distinct inventory wrappers and native position/chunk invalidation");
    }

    public static void verify() {
        var lease = new NativePortFixture();
        var state = Nexus.ZONE_PROXY.get().defaultBlockState();
        var proxy = new ZoneProxyBlockEntity(BlockPos.ZERO, state);
        proxy.virtual(lease, null);
        var cap = Capabilities.ItemHandler.BLOCK;
        assert cap.getCapability(null, BlockPos.ZERO, state, proxy, null) == null;
        assert cap.getCapability(null, BlockPos.ZERO, state, proxy, Direction.SOUTH) == null;
        var items = cap.getCapability(null, BlockPos.ZERO, state, proxy, Direction.NORTH);
        var fluids = Capabilities.FluidHandler.BLOCK.getCapability(null, BlockPos.ZERO, state, proxy, Direction.DOWN);
        var energy = Capabilities.EnergyStorage.BLOCK.getCapability(null, BlockPos.ZERO, state, proxy, Direction.EAST);
        assert items != null && fluids != null && energy != null;
        var preview = items.getStackInSlot(0);
        assert preview.getCount() == 7 && fluids.getFluidInTank(0).getAmount() == 150 && energy.getEnergyStored() == 90;
        assert items.extractItem(0,7,true).isEmpty() && fluids.drain(150, IFluidHandler.FluidAction.SIMULATE).isEmpty()
            && energy.extractEnergy(90,true) == 0 && lease.pulls == 0 && lease.changes == 0;
        assert items.insertItem(0,preview,true).isEmpty() && lease.changes == 0;
        assert items.insertItem(0,preview,false).isEmpty() && lease.changes == 1;
        var saved = proxy.saveCustomOnly(ModernPlatform.registries());
        var restored = new ZoneProxyBlockEntity(BlockPos.ZERO, state);
        restored.loadWithComponents(saved, ModernPlatform.registries());
        assert restored.checkpoint(false).items().getFirst().amount() == 7;
        lease.writable = false;
        assert items.extractItem(0,7,false).getCount() == 7 && items.extractItem(0,7,false).isEmpty();
        lease.open = false;
        proxy.setRemoved();
        assert items.getStackInSlot(0).isEmpty() && items.insertItem(0,preview,false) == preview;
        assert energy.extractEnergy(10,false) == 0 && lease.changes == 2;
        var unit=new PortableItem(new ItemIdentity("example:absent","{tag:{private:7s}}"),1,null,
            "1.20.1-"+"a".repeat(64),16);
        var foreign=BoundaryTransferLedger.Resource.item(unit,3);
        var missing=ItemResources.stack(foreign);
        assert missing.is(Nexus.UNAVAILABLE_ITEM.get()) && missing.getMaxStackSize()==16;
        assert NativeMethods.represents(foreign) && ItemResources.capture(missing).equals(foreign);
        var stack = new ItemStack(Items.STONE, 12);
        stack.remove(net.minecraft.core.component.DataComponents.RARITY);
        var sample = ItemResources.capture(stack);
        assert NativeMethods.represents(sample) && ItemStack.matches(stack, ItemResources.stack(sample));
        System.out.println("PASS NeoForge sided inventory, fluid, energy, simulation, settlement, invalidation and component identity");
    }
}
