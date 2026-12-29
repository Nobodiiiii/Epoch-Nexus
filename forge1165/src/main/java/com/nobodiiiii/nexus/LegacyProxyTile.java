package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.PortCall.Method;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.util.Direction;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.CapabilityEnergy;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraft.block.BlockState;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;

public final class LegacyProxyTile extends LegacyBuffer {
    private final LazyOptional<?>[] views = new LazyOptional<?>[7];

    @Override public CompoundNBT save(CompoundNBT data) {
        storeBuffer(data);
        return super.save(data);
    }
    @Override public void load(BlockState state, CompoundNBT data) {
        super.load(state,data);
        loadBuffer(data);
    }
    @Override public void invalidateCaps() {
        super.invalidateCaps();
        invalidateViews();
    }
    private void invalidateViews() {
        for (int i = 0; i < views.length; i++) if (views[i] != null) {
            views[i].invalidate();
            views[i] = null;
        }
    }
    @Override void bind(LegacyBox box, long pos, int mask) {
        if (mask != mask()) invalidateViews();
        super.bind(box,pos,mask);
    }

    @Override public <T> LazyOptional<T> getCapability(Capability<T> capability, Direction side) {
        Kind kind = capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY ? Kind.ITEM :
            capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY ? Kind.FLUID :
            capability == CapabilityEnergy.ENERGY ? Kind.ENERGY : null;
        if (kind == null) return virtual() ? LazyOptional.empty() : super.getCapability(capability,side);
        if (isRemoved() || !lookup(kind,side == null ? -1 : side.ordinal(),false)) return LazyOptional.empty();
        int index = side == null ? 6 : side.ordinal();
        if (views[index] == null) views[index] = LazyOptional.of(() -> new Face(index == 6 ? -1 : index));
        return views[index].cast();
    }

    private final class Face implements IItemHandler, IFluidHandler, IEnergyStorage {
        final int face;
        Face(int face) { this.face = face; }
        @Override public int getSlots() { return number(Method.SIZE,Kind.ITEM,face,0,SLOTS); }
        @Override public ItemStack getStackInSlot(int slot) { return preview(slot, face); }
        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) { return insert(slot, face, stack, simulate); }
        @Override public ItemStack extractItem(int slot, int count, boolean simulate) { return extract(slot, face, count, simulate); }
        @Override public int getSlotLimit(int slot) { return number(Method.LIMIT,Kind.ITEM,face,slot,Integer.MAX_VALUE); }
        @Override public boolean isItemValid(int slot, ItemStack stack) { return valid(slot,face,LegacyItems.resource(stack,stack.getCount())); }
        @Override public int getTanks() { return number(Method.SIZE,Kind.FLUID,face,0,1); }
        @Override public int getTankCapacity(int index) { return number(Method.LIMIT,Kind.FLUID,face,index,index==0 ? CAPACITY : 0); }
        @Override public boolean isFluidValid(int index, FluidStack stack) { return valid(index,face,resource(stack,stack.getAmount())); }
        private FluidStack view(FluidStack value) { return value == null ? FluidStack.EMPTY : value; }
        @Override public FluidStack getFluidInTank(int index) { return view(tank(face,index)); }
        @Override public int fill(FluidStack value, FluidAction action) { return fillBuffer(face, value, action.execute()); }
        @Override public FluidStack drain(FluidStack value, FluidAction action) {
            return view(drainBuffer(face,value,value.getAmount(),action.execute()));
        }
        @Override public FluidStack drain(int max, FluidAction action) { return view(drainBuffer(face,null,max,action.execute())); }
        @Override public int receiveEnergy(int amount, boolean simulate) { return energy(face, amount, true, simulate); }
        @Override public int extractEnergy(int amount, boolean simulate) { return energy(face, amount, false, simulate); }
        @Override public int getEnergyStored() { return energyStored(face); }
        @Override public int getMaxEnergyStored() { return number(Method.LIMIT,Kind.ENERGY,face,0,ENERGY); }
        @Override public boolean canReceive() { return number(Method.CAN_INSERT,Kind.ENERGY,face,0,1)!=0; }
        @Override public boolean canExtract() { return number(Method.CAN_EXTRACT,Kind.ENERGY,face,0,1)!=0; }
    }
}
