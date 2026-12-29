package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.Direction;
import net.minecraftforge.energy.*;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.*;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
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

    static boolean has(TileEntity tile,int side,Kind kind) {
        return optional(tile,side,kind).isPresent();
    }
    static long fluidBalance(Object handler,Query q) {
        IFluidHandler tank=(IFluidHandler)handler;
        FluidStack requested=LegacyBuffer.fluid(q.resource()!=null ? q.resource() : q.witness());
        if (requested==null) return -1;
        return com.nobodiiiii.nexus.box.CapabilitySession.Access.fluidBalance(q,tank.getTanks(),i -> {
            FluidStack stored=tank.getFluidInTank(i);
            return stored.isFluidEqual(requested) ? fluidResult(stored) : Result.ZERO;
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
            if (q.method()==Method.SIZE) return Result.number(tank.getTanks());
            if (!q.method().moves() && slot>=tank.getTanks()) return Result.ZERO;
            IFluidHandler.FluidAction action=q.writes() ? IFluidHandler.FluidAction.EXECUTE : IFluidHandler.FluidAction.SIMULATE;
            switch (q.method()) {
                case READ: return fluidResult(tank.getFluidInTank(slot));
                case LIMIT: return Result.number(tank.getTankCapacity(slot));
                case VALID: return Result.flag(tank.isFluidValid(slot,LegacyBuffer.fluid(value)));
                case INSERT: case TEST_INSERT: return Result.number(tank.fill(LegacyBuffer.fluid(value),action));
                case EXTRACT: case TEST_EXTRACT:
                    return fluidResult(value==null ? tank.drain(q.amount(),action) : tank.drain(LegacyBuffer.fluid(value),action));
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

    static com.nobodiiiii.nexus.box.PortGenerations.Handler resolve(TileEntity tile,int side,Kind kind,boolean probe) {
        net.minecraftforge.common.util.LazyOptional<?> token=optional(tile,side,kind);
        return com.nobodiiiii.nexus.box.PortGenerations.Handler.watched(token.orElse(null),token,
            net.minecraftforge.common.util.LazyOptional::isPresent);
    }
    static Object handler(TileEntity tile, int side, Kind kind) {
        return optional(tile,side,kind).orElse(null);
    }
    private static net.minecraftforge.common.util.LazyOptional<?> optional(TileEntity tile,int side,Kind kind) {
        if (tile == null || tile.isRemoved() || side < -1 || side > 5) return net.minecraftforge.common.util.LazyOptional.empty();
        Direction face = side < 0 ? null : Direction.values()[side];
        switch (kind) {
            case ITEM: return tile.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY,face);
            case FLUID: return tile.getCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY,face);
            case ENERGY: return tile.getCapability(CapabilityEnergy.ENERGY,face);
            default: return net.minecraftforge.common.util.LazyOptional.empty();
        }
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
                IFluidHandler tanks = (IFluidHandler)handler;
                for (int i = 0; i < Math.min(256,tanks.getTanks()); i++) {
                    FluidStack fluid = tanks.getFluidInTank(i);
                    Resource sample = LegacyBuffer.resource(fluid,fluid.getAmount());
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
                fluid.setAmount(amount);
                IFluidHandler.FluidAction action = simulate ? IFluidHandler.FluidAction.SIMULATE : IFluidHandler.FluidAction.EXECUTE;
                IFluidHandler tank = (IFluidHandler)handler;
                if (put) return tank.fill(fluid, action);
                FluidStack drained = tank.drain(fluid, action);
                return fluid.isFluidEqual(drained) ? drained.getAmount() : 0;
            case ENERGY:
                IEnergyStorage energy = (IEnergyStorage)handler;
                return put ? energy.receiveEnergy(amount, simulate) : energy.extractEnergy(amount, simulate);
            default: return 0;
        }
    }
}
