package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Nexus;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;

abstract class ProxyBindings extends BlockEntity {
    ProxyBindings(BlockPos pos, BlockState state) { super(Nexus.ZONE_PROXY_ENTITY.get(), pos, state); }
    abstract void readBuffer(CompoundTag data);
    abstract void writeBuffer(CompoundTag data);
    abstract void clearPorts();
    abstract boolean exposes(int face, int capability);
    abstract boolean lookup(int face, int capability);
    abstract boolean virtual();
    abstract ZoneProxyBlockEntity.Port port(int face);

    @Override public void load(CompoundTag data) { super.load(data); readBuffer(data); }
    @Override protected void saveAdditional(CompoundTag data) { super.saveAdditional(data); writeBuffer(data); }

    void changedPorts() { invalidateCaps(); reviveCaps(); }
    @Override public void invalidateCaps() { super.invalidateCaps(); clearPorts(); }
    abstract static class NativePort implements IItemHandler, IFluidHandler, IEnergyStorage {
        final LazyOptional<IItemHandler> items = LazyOptional.of(() -> this);
        final LazyOptional<IFluidHandler> fluids = LazyOptional.of(() -> this);
        final LazyOptional<IEnergyStorage> energy = LazyOptional.of(() -> this);
        void invalidate() { items.invalidate(); fluids.invalidate(); energy.invalidate(); }
    }

    @Override public <T> LazyOptional<T> getCapability(Capability<T> capability, Direction face) {
        int side = face == null ? -1 : face.get3DDataValue();
        if (capability == BoxPlatform.items()) return lookup(side,ProxyBlockFlags.CAP_ITEM) ? port(side).items.cast() : LazyOptional.empty();
        if (capability == BoxPlatform.fluids()) return lookup(side,ProxyBlockFlags.CAP_FLUID) ? port(side).fluids.cast() : LazyOptional.empty();
        if (capability == BoxPlatform.energy()) return lookup(side,ProxyBlockFlags.CAP_ENERGY) ? port(side).energy.cast() : LazyOptional.empty();
        if (virtual()) return LazyOptional.empty();
        return super.getCapability(capability, face);
    }

}
