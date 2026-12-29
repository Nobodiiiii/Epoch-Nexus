package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import net.minecraft.inventory.*;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.fluids.*;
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
        FluidTankInfo[] tanks=((IFluidHandler)nativeHandler).getTankInfo(direction(q.face()));
        return tanks==null ? -1 : com.nobodiiiii.nexus.box.CapabilitySession.Access.fluidBalance(q,tanks.length,
            i -> tanks[i]==null ? null : fluidResult(tanks[i].fluid));
    }

    static Result dispatch(Object nativeHandler,Query q) {
        int slot=q.slot();
        Resource value=q.resource();
        if (q.kind()==Kind.ITEM) {
            IInventory inventory=(IInventory)nativeHandler;
            int[] available=slots(inventory,q.face());
            if (q.method()==Method.SIZE) return Result.number(available.length);
            if (slot>=available.length) return Result.ZERO;
            int index=available[slot];
            if (index<0 || index>=inventory.getSizeInventory()) return Result.ZERO;
            ISidedInventory sided=inventory instanceof ISidedInventory ? (ISidedInventory)inventory : null;
            ItemStack held=inventory.getStackInSlot(index);
            switch (q.method()) {
                case READ: return itemResult(held);
                case LIMIT: return Result.number(inventory.getInventoryStackLimit());
                case VALID: case INSERT: case TEST_INSERT:
                    ItemStack item=LegacyItems.item(value,1);
                    if (LegacyStacks.empty(item) || !inventory.isItemValidForSlot(index,item)
                        || sided!=null && !sided.canInsertItem(index,item,q.face())) return Result.ZERO;
                    if (q.method()==Method.VALID) return Result.flag(true);
                    if (held!=null && (!held.isItemEqual(item) || !ItemStack.areItemStackTagsEqual(held,item))) return Result.ZERO;
                    int before=LegacyStacks.count(held);
                    int capacity=Math.min(inventory.getInventoryStackLimit(),item.getMaxStackSize());
                    int moved=Math.min(q.amount(),Math.max(0,capacity-before));
                    if (q.writes() && moved>0) {
                        inventory.setInventorySlotContents(index,LegacyStacks.copy(item,before+moved));
                        inventory.markDirty();
                        ItemStack current=inventory.getStackInSlot(index);
                        if (!q.matches(LegacyItems.resource(current,1))) throw new IllegalStateException("Incompatible inventory result");
                        moved=LegacyStacks.count(current)-before;
                    }
                    return Result.number(moved);
                case EXTRACT: case TEST_EXTRACT:
                    if (LegacyStacks.empty(held) || sided!=null && !sided.canExtractItem(index,held,q.face())) return Result.ZERO;
                    int quantity=Math.min(q.amount(),LegacyStacks.count(held));
                    if (!q.writes()) return itemResult(LegacyStacks.copy(held,quantity));
                    ItemStack taken=inventory.decrStackSize(index,quantity);
                    inventory.markDirty();
                    return itemResult(taken);
                default: return null;
            }
        }
        if (q.kind()==Kind.FLUID) {
            IFluidHandler tank=(IFluidHandler)nativeHandler;
            if (q.method().inserting()) return Result.number(tank.fill(direction(q.face()),LegacyBuffer.fluid(value),q.writes()));
            if (q.method().moves()) return fluidResult(value==null ? tank.drain(direction(q.face()),q.amount(),q.writes())
                : tank.drain(direction(q.face()),LegacyBuffer.fluid(value),q.writes()));
            FluidTankInfo[] info=tank.getTankInfo(direction(q.face()));
            if (info==null) return Result.ZERO;
            if (q.method()==Method.SIZE) return Result.number(info.length);
            if (slot>=info.length || info[slot]==null) return Result.ZERO;
            switch (q.method()) {
                case READ: return fluidResult(info[slot].fluid);
                case LIMIT: return Result.number(info[slot].capacity);
                case VALID: return Result.flag(tank.canFill(direction(q.face()),LegacyBuffer.fluid(value).getFluid()));
                default: return null;
            }
        }
        return null;
    }
    private static ForgeDirection direction(int side) { return side < 0 ? ForgeDirection.UNKNOWN : ForgeDirection.getOrientation(side); }

    static boolean has(TileEntity tile,int side,Kind kind) { return handler(tile,side,kind)!=null; }
    static com.nobodiiiii.nexus.box.PortGenerations.Handler resolve(TileEntity tile,int side,Kind kind,boolean inventoryAdapter) {
        return new com.nobodiiiii.nexus.box.PortGenerations.Handler(handler(tile,side,kind));
    }
    static Object handler(TileEntity tile, int side, Kind kind) {
        if (tile == null || tile.isInvalid() || side < -1 || side > 5) return null;
        if (kind == Kind.ITEM && tile instanceof IInventory && (side >= 0 || !(tile instanceof ISidedInventory))) return tile;
        if (kind == Kind.FLUID && tile instanceof IFluidHandler) return tile;
        return null;
    }

    private static int[] slots(IInventory inv, int face) {
        if (inv instanceof ISidedInventory) return ((ISidedInventory)inv).getAccessibleSlotsFromSide(face);
        int[] out = new int[Math.min(256, inv.getSizeInventory())];
        for (int i = 0; i < out.length; i++) out[i] = i;
        return out;
    }

    static void sample(Object handler, Kind kind, int face, List<Resource> out) {
        if (kind == Kind.ITEM) {
            IInventory inventory = (IInventory)handler;
            for (int i : slots(inventory, face)) {
                if (i < 0 || i >= inventory.getSizeInventory()) continue;
                ItemStack item = inventory.getStackInSlot(i);
                if (inventory instanceof ISidedInventory && item != null && !((ISidedInventory)inventory).canExtractItem(i, item, face)) continue;
                Resource value = LegacyItems.resource(item, LegacyStacks.count(item));
                BoxWire.Stock.addItem(out, value);
                if (out.size() >= BoxWire.Stock.SLOTS) break;
            }
        } else if (kind == Kind.FLUID) {
            FluidTankInfo[] tanks = ((IFluidHandler)handler).getTankInfo(direction(face));
            if (tanks == null) return;
            for (FluidTankInfo tank : tanks) {
                if (tank == null || tank.fluid == null) continue;
                Resource sample = LegacyBuffer.resource(tank.fluid, tank.fluid.amount);
                if (sample != null) { out.add(sample); break; }
            }
        }
    }

    static int move(Object handler, int face, Resource resource, int amount, boolean put, boolean simulate) {
        if (resource.kind() == Kind.FLUID) {
            FluidStack fluid = LegacyBuffer.fluid(resource);
            if (fluid == null) return 0;
            fluid.amount = amount;
            IFluidHandler tank = (IFluidHandler)handler;
            if (put) return tank.fill(direction(face), fluid, !simulate);
            FluidStack drained = tank.drain(direction(face), fluid, !simulate);
            return fluid.isFluidEqual(drained) ? drained.amount : 0;
        }
        if (resource.kind() != Kind.ITEM) return 0;
        int remaining = amount;
        IInventory inventory = (IInventory)handler;
        ISidedInventory sided = inventory instanceof ISidedInventory ? (ISidedInventory)inventory : null;
        ItemStack item = LegacyItems.item(resource, 1);
        if (LegacyStacks.empty(item)) return 0;
        for (int slot : slots(inventory, face)) {
            if (remaining <= 0) break;
            if (slot < 0 || slot >= inventory.getSizeInventory()) continue;
            ItemStack held = inventory.getStackInSlot(slot);
            if (put) {
                if (!inventory.isItemValidForSlot(slot, item) || sided != null && !sided.canInsertItem(slot, item, face)) continue;
                if (held != null && (!held.isItemEqual(item) || !ItemStack.areItemStackTagsEqual(held, item))) continue;
                int old = LegacyStacks.count(held);
                int cap = Math.min(inventory.getInventoryStackLimit(), item.getMaxStackSize());
                int changed = Math.min(remaining, Math.max(0, cap - old));
                if (!simulate && changed > 0) inventory.setInventorySlotContents(slot, LegacyStacks.copy(item, old + changed));
                remaining -= changed;
            } else {
                if (!LegacyResources.matches(resource, LegacyItems.resource(held, 1)) ||
                    sided != null && !sided.canExtractItem(slot, held, face)) continue;
                int changed = Math.min(remaining, held.stackSize);
                if (!simulate) {
                    ItemStack got = inventory.decrStackSize(slot, changed);
                    changed = LegacyStacks.count(got);
                    if (changed != 0 && !LegacyResources.matches(resource, LegacyItems.resource(got, 1)))
                        throw new IllegalStateException("原生物品提取结果不匹配");
                }
                remaining -= changed;
            }
        }
        return amount - remaining;
    }
}
