package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.PortCall.Method;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.CapabilityEnergy;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;

public final class LegacyProxyTile extends LegacyBuffer {
    private final Face[] views = new Face[7];

    @Override public boolean shouldRefresh(net.minecraft.world.World world, net.minecraft.util.math.BlockPos pos,
            net.minecraft.block.state.IBlockState before, net.minecraft.block.state.IBlockState after) {
        return before.getBlock() != after.getBlock() || !after.getBlock().hasTileEntity(after);
    }

    @Override public NBTTagCompound writeToNBT(NBTTagCompound data) {
        super.writeToNBT(data);
        storeBuffer(data);
        return data;
    }
    @Override public void readFromNBT(NBTTagCompound data) { super.readFromNBT(data); loadBuffer(data); }

    @Override public boolean hasCapability(Capability<?> capability, EnumFacing side) {
        int face = side == null ? -1 : side.getIndex();
        if (capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY) return lookup(Kind.ITEM,face,true);
        if (capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY) return lookup(Kind.FLUID,face,true);
        if (capability == CapabilityEnergy.ENERGY) return lookup(Kind.ENERGY,face,true);
        return !virtual() && super.hasCapability(capability, side);
    }

    @SuppressWarnings("unchecked")
    @Override public <T> T getCapability(Capability<T> capability, EnumFacing side) {
        if (capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY ||
            capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY || capability == CapabilityEnergy.ENERGY) {
            Kind kind=capability==CapabilityItemHandler.ITEM_HANDLER_CAPABILITY ? Kind.ITEM
                : capability==CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY ? Kind.FLUID : Kind.ENERGY;
            if (!lookup(kind,side==null ? -1 : side.getIndex(),false)) return null;
            int index = side == null ? 6 : side.getIndex();
            if (views[index] == null) views[index] = new Face(side == null ? -1 : index);
            return (T)views[index];
        }
        return virtual() ? null : super.getCapability(capability, side);
    }

    private final class Face implements IItemHandler, IFluidHandler, IEnergyStorage {
        final int face;
        Face(int face) { this.face = face; }
        @Override public int getSlots() { return number(Method.SIZE,Kind.ITEM,face,0,SLOTS); }
        @Override public boolean isItemValid(int slot, ItemStack stack) {
            return valid(slot, face, LegacyItems.resource(stack, LegacyStacks.count(stack)));
        }
        @Override public ItemStack getStackInSlot(int slot) { return preview(slot, face); }
        @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) { return insert(slot, face, stack, simulate); }
        @Override public ItemStack extractItem(int slot, int count, boolean simulate) { return extract(slot, face, count, simulate); }
        @Override public int getSlotLimit(int slot) { return number(Method.LIMIT,Kind.ITEM,face,slot,Integer.MAX_VALUE); }
        @Override public IFluidTankProperties[] getTankProperties() {
            int count=Math.min(256,number(Method.SIZE,Kind.FLUID,face,0,1));
            IFluidTankProperties[] tanks=new IFluidTankProperties[count];
            for (int i=0;i<count;i++) {
                final int index = i;
                tanks[i]=new net.minecraftforge.fluids.capability.FluidTankProperties(
                    tank(face,i),number(Method.LIMIT,Kind.FLUID,face,i,CAPACITY)) {
                    @Override public boolean canFillFluidType(FluidStack fluid) {
                        return fluid != null && valid(index, face, resource(fluid, fluid.amount));
                    }
                };
            }
            return tanks;
        }
        @Override public int fill(FluidStack value, boolean execute) { return fillBuffer(face, value, execute); }
        @Override public FluidStack drain(FluidStack value, boolean execute) {
            return value == null ? null : drainBuffer(face, value, value.amount, execute);
        }
        @Override public FluidStack drain(int max, boolean execute) { return drainBuffer(face, null, max, execute); }
        @Override public int receiveEnergy(int amount, boolean simulate) { return energy(face, amount, true, simulate); }
        @Override public int extractEnergy(int amount, boolean simulate) { return energy(face, amount, false, simulate); }
        @Override public int getEnergyStored() { return energyStored(face); }
        @Override public int getMaxEnergyStored() { return number(Method.LIMIT,Kind.ENERGY,face,0,ENERGY); }
        @Override public boolean canReceive() { return number(Method.CAN_INSERT,Kind.ENERGY,face,0,1)!=0; }
        @Override public boolean canExtract() { return number(Method.CAN_EXTRACT,Kind.ENERGY,face,0,1)!=0; }
    }
}
