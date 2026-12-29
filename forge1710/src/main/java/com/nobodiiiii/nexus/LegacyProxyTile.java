package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.fluids.*;

/** A sided 1.7 inventory and Forge fluid handler. No RF implementation is assumed. */
public final class LegacyProxyTile extends LegacyBuffer implements ISidedInventory, IFluidHandler {
    @Override public void writeToNBT(NBTTagCompound data) { super.writeToNBT(data); storeBuffer(data); }
    @Override public void readFromNBT(NBTTagCompound data) { super.readFromNBT(data); loadBuffer(data); }
    @Override public boolean canUpdate() { return false; }
    @Override public boolean shouldRefresh(net.minecraft.block.Block before, net.minecraft.block.Block after,
            int oldMeta, int newMeta, net.minecraft.world.World world, int x, int y, int z) {
        return before != after || !after.hasTileEntity(newMeta);
    }

    private static int face(int slot) { return slot / SLOTS - 1; }
    @Override public int getSizeInventory() { return active(Kind.ITEM) ? SLOTS * 7 : 0; }
    @Override public int[] getAccessibleSlotsFromSide(int side) {
        if (!active(Kind.ITEM,side) || side < 0 || side > 5) return new int[0];
        int[] slots = new int[SLOTS];
        for (int i = 0; i < SLOTS; i++) slots[i] = (side + 1) * SLOTS + i;
        return slots;
    }
    @Override public ItemStack getStackInSlot(int slot) {
        if (slot<0 || slot>=SLOTS*7) return null;
        int face = face(slot);
        // IInventory has no failure result for setInventorySlotContents, and callers can
        // mutate returned stacks in place. Expose only assets already held by this inventory.
        return peek(slot%SLOTS,face);
    }
    @Override public ItemStack decrStackSize(int slot, int count) {
        return slot<0 || slot>=SLOTS*7 ? null : extract(slot % SLOTS, face(slot), count, false);
    }
    @Override public ItemStack getStackInSlotOnClosing(int slot) { return null; }
    @Override public void setInventorySlotContents(int slot, ItemStack stack) {
        if (slot>=0 && slot<SLOTS*7) acceptSetter(slot%SLOTS,face(slot),stack);
    }
    @Override public boolean isItemValidForSlot(int slot, ItemStack stack) {
        return slot>=0 && slot<SLOTS*7 && acceptsSetter(slot%SLOTS,face(slot),stack);
    }
    @Override public boolean canInsertItem(int slot, ItemStack stack, int side) {
        return side>=0 && side<=5 && face(slot) == side && isItemValidForSlot(slot, stack);
    }
    @Override public boolean canExtractItem(int slot, ItemStack stack, int side) {
        return side>=0 && side<=5 && face(slot) == side && !LegacyStacks.empty(getStackInSlot(slot));
    }
    @Override public String getInventoryName() { return "tile.epoch_nexus.zone_proxy.name"; }
    @Override public boolean hasCustomInventoryName() { return false; }
    @Override public int getInventoryStackLimit() { return Integer.MAX_VALUE; }
    @Override public boolean isUseableByPlayer(EntityPlayer player) { return false; }
    @Override public void openInventory() {}
    @Override public void closeInventory() {}

    private static int side(ForgeDirection from) { return from == null || from == ForgeDirection.UNKNOWN ? -1 : from.ordinal(); }
    @Override public int fill(ForgeDirection from, FluidStack value, boolean execute) {
        return fillBuffer(side(from), value, execute);
    }
    @Override public FluidStack drain(ForgeDirection from, FluidStack stack, boolean execute) {
        return stack == null ? null : drainBuffer(side(from), stack, stack.amount, execute);
    }
    @Override public FluidStack drain(ForgeDirection from, int max, boolean execute) {
        return drainBuffer(side(from), null, max, execute);
    }
    @Override public boolean canFill(ForgeDirection from, Fluid fluid) { return active(Kind.FLUID,side(from)); }
    @Override public boolean canDrain(ForgeDirection from, Fluid fluid) { return active(Kind.FLUID,side(from)); }
    @Override public FluidTankInfo[] getTankInfo(ForgeDirection from) {
        return active(Kind.FLUID,side(from)) ? new FluidTankInfo[]{new FluidTankInfo(tank(side(from)), CAPACITY)} : new FluidTankInfo[0];
    }
}
