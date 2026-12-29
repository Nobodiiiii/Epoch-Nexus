package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.PortGenerations.Handler;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.energy.*;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.*;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.wrapper.InvWrapper;
import net.minecraftforge.items.wrapper.SidedInvWrapper;
import java.util.List;

final class LegacyHandlers {
    private LegacyHandlers() {}

    private static Result itemResult(ItemStack value) {
        if (LegacyStacks.empty(value)) return Result.ZERO;
        Resource item=LegacyItems.resource(value,LegacyStacks.count(value));
        if (item==null) throw new IllegalArgumentException("Unrepresentable inventory result");
        return Result.resource(item);
    }
    private static Result fluidResult(FluidStack value) {
        if (value==null || LegacyBuffer.amount(value)<=0) return Result.ZERO;
        Resource fluid=LegacyBuffer.resource(value,LegacyBuffer.amount(value));
        if (fluid==null) throw new IllegalArgumentException("Unrepresentable fluid result");
        return Result.resource(fluid);
    }

    static long fluidBalance(Object nativeHandler,Query q) {
        // The legacy API returns the entire array. Fetch it once per measurement,
        // and fetch it again if a provider throws after a partial transfer.
        IFluidTankProperties[] tanks=((IFluidHandler)nativeHandler).getTankProperties();
        FluidStack requested=LegacyBuffer.fluid(q.resource()!=null ? q.resource() : q.witness());
        if (tanks==null || requested==null) return -1;
        return com.nobodiiiii.nexus.box.CapabilitySession.Access.fluidBalance(q,tanks.length,i -> {
            if (tanks[i]==null) return null;
            FluidStack stored=tanks[i].getContents();
            return stored!=null && stored.isFluidEqual(requested) ? fluidResult(stored) : Result.ZERO;
        });
    }

    static Result dispatch(Object nativeHandler,Query q) {
        int slot=q.slot();
        Resource value=q.resource();
        if (q.kind()==Kind.ITEM) {
            IItemHandler inventory=(IItemHandler)nativeHandler;
            if (q.method()==Method.SIZE) return Result.number(inventory.getSlots());
            if (slot>=inventory.getSlots()) return Result.ZERO;
            switch (q.method()) {
                case READ: return itemResult(inventory.getStackInSlot(slot));
                case LIMIT: return Result.number(inventory.getSlotLimit(slot));
                case VALID: return Result.flag(inventory.isItemValid(slot,LegacyItems.item(value,Math.toIntExact(value.amount()))));
                case INSERT: case TEST_INSERT:
                    ItemStack left=inventory.insertItem(slot,LegacyItems.item(value,q.amount()),!q.writes());
                    if (!LegacyStacks.empty(left) && !q.matches(LegacyItems.resource(left,1)))
                        throw new IllegalStateException("Incompatible insertion remainder");
                    return Result.number(q.amount()-LegacyStacks.count(left));
                case EXTRACT: case TEST_EXTRACT: return itemResult(inventory.extractItem(slot,q.amount(),!q.writes()));
                default: return null;
            }
        }
        if (q.kind()==Kind.FLUID) {
            IFluidHandler tank=(IFluidHandler)nativeHandler;
            if (q.method().inserting()) return Result.number(tank.fill(LegacyBuffer.fluid(value),q.writes()));
            if (q.method().moves()) return fluidResult(value==null ? tank.drain(q.amount(),q.writes())
                : tank.drain(LegacyBuffer.fluid(value),q.writes()));
            IFluidTankProperties[] info=tank.getTankProperties();
            if (info==null) return Result.ZERO;
            if (q.method()==Method.SIZE) return Result.number(info.length);
            if (slot>=info.length || info[slot]==null) return Result.ZERO;
            switch (q.method()) {
                case READ: return fluidResult(info[slot].getContents());
                case LIMIT: return Result.number(info[slot].getCapacity());
                case VALID: return Result.flag(info[slot].canFillFluidType(LegacyBuffer.fluid(value)));
                default: return null;
            }
        }
        if (q.kind()!=Kind.ENERGY) return null;
        IEnergyStorage energy=(IEnergyStorage)nativeHandler;
        switch (q.method()) {
            case READ: return Result.number(energy.getEnergyStored());
            case LIMIT: return Result.number(energy.getMaxEnergyStored());
            case CAN_INSERT: return Result.flag(energy.canReceive());
            case CAN_EXTRACT: return Result.flag(energy.canExtract());
            case INSERT: case TEST_INSERT: return Result.number(energy.receiveEnergy(q.amount(),!q.writes()));
            case EXTRACT: case TEST_EXTRACT: return Result.number(energy.extractEnergy(q.amount(),!q.writes()));
            default: return null;
        }
    }

    private static final Handler ABSENT = new Handler(null);
    static Object handler(TileEntity tile, int side, Kind kind) {
        return resolve(tile,side,kind).value();
    }
    static boolean has(TileEntity tile,int side,Kind kind) {
        if (tile==null || tile.isInvalid() || side < -1 || side > 5) return false;
        EnumFacing face=side<0 ? null : EnumFacing.byIndex(side);
        switch (kind) {
            case ITEM: return tile.hasCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY,face);
            case FLUID: return tile.hasCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY,face);
            case ENERGY: return tile.hasCapability(CapabilityEnergy.ENERGY,face);
            default: return false;
        }
    }
    static Handler resolve(TileEntity tile,int side,Kind kind) {
        return resolve(tile,side,kind,true);
    }
    static Handler resolve(TileEntity tile,int side,Kind kind,boolean inventoryAdapter) {
        if (tile == null || tile.isInvalid() || side < -1 || side > 5) return ABSENT;
        EnumFacing face = side < 0 ? null : EnumFacing.byIndex(side);
        Object handler;
        switch (kind) {
            case ITEM:
                IItemHandler items = tile.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, face);
                if (items != null) return new Handler(items);
                if (!inventoryAdapter) return ABSENT;
                // Only wrappers created here are known to delegate to this exact inventory.
                if (tile instanceof ISidedInventory) return face == null ? ABSENT
                    : new Handler(new SidedInvWrapper((ISidedInventory)tile,face),tile,null);
                return tile instanceof IInventory ? new Handler(new InvWrapper((IInventory)tile),tile,null) : ABSENT;
            case FLUID: handler=tile.getCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, face); break;
            case ENERGY: handler=tile.getCapability(CapabilityEnergy.ENERGY, face); break;
            default: return ABSENT;
        }
        return handler==null ? ABSENT : new Handler(handler);
    }

    static void sample(Object handler, Kind kind, int face, List<Resource> out) {
        switch (kind) {
            case ITEM:
                IItemHandler inventory = (IItemHandler) handler;
                for (int i = 0; i < Math.min(256, inventory.getSlots()) && out.size() < BoxWire.Stock.SLOTS; i++) {
                    ItemStack item = inventory.getStackInSlot(i);
                    Resource value = LegacyItems.resource(item, LegacyStacks.count(item));
                    BoxWire.Stock.addItem(out, value);
                }
                break;
            case FLUID:
                for (IFluidTankProperties tank : ((IFluidHandler)handler).getTankProperties()) {
                    FluidStack fluid = tank.getContents();
                    Resource sample = fluid == null ? null : LegacyBuffer.resource(fluid, fluid.amount);
                    if (sample != null) { out.add(sample); break; }
                }
                break;
            case ENERGY:
                int available = ((IEnergyStorage)handler).getEnergyStored();
                if (available > 0) out.add(Resource.energy(available));
                break;
        }
    }

    static int move(Object handler, int face, Resource request, int amount, boolean put, boolean simulate) {
        switch (request.kind()) {
            case ITEM:
                IItemHandler inventory = (IItemHandler) handler;
                int remaining = amount;
                ItemStack item = LegacyItems.item(request, 1);
                if (item.isEmpty()) return 0;
                for (int i = 0; i < Math.min(256, inventory.getSlots()) && remaining > 0; i++) {
                    if (put) {
                        ItemStack remainder = inventory.insertItem(i, LegacyStacks.copy(item, remaining), simulate);
                        remaining = remainder.getCount();
                    } else {
                        ItemStack slot = inventory.getStackInSlot(i);
                        if (!LegacyResources.matches(request, LegacyItems.resource(slot, 1))) continue;
                        ItemStack taken = inventory.extractItem(i, remaining, simulate);
                        if (!taken.isEmpty() && !LegacyResources.matches(request, LegacyItems.resource(taken, 1)))
                            throw new IllegalStateException("原生物品提取结果不匹配");
                        remaining -= taken.getCount();
                    }
                }
                return amount - remaining;
            case FLUID:
                FluidStack fluid = LegacyBuffer.fluid(request);
                if (fluid == null) return 0;
                fluid.amount = amount;
                IFluidHandler tank = (IFluidHandler)handler;
                if (put) return tank.fill(fluid, !simulate);
                FluidStack drained = tank.drain(fluid, !simulate);
                return fluid.isFluidEqual(drained) ? drained.amount : 0;
            case ENERGY:
                IEnergyStorage energy = (IEnergyStorage)handler;
                return put ? energy.receiveEnergy(amount, simulate) : energy.extractEnergy(amount, simulate);
            default: return 0;
        }
    }
}
