package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Nexus;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.minecraft.core.HolderLookup;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

abstract class ProxyBindings extends BlockEntity {
    ProxyBindings(BlockPos pos, BlockState state) { super(Nexus.ZONE_PROXY_ENTITY.get(), pos, state); }
    abstract void readBuffer(CompoundTag data);
    abstract void writeBuffer(CompoundTag data);
    abstract void clearPorts();
    abstract boolean exposes(int face, int capability);
    abstract boolean virtual();
    abstract ZoneProxyBlockEntity.Port port(int face);

    @Override protected void loadAdditional(CompoundTag data, HolderLookup.Provider registries) {
        super.loadAdditional(data, registries);
        readBuffer(data);
    }
    @Override protected void saveAdditional(CompoundTag data, HolderLookup.Provider registries) {
        super.saveAdditional(data, registries);
        writeBuffer(data);
    }
    void changedPorts() {
        clearPorts();
        if (level != null && !virtual()) level.invalidateCapabilities(worldPosition);
    }
    @Override public void setRemoved() {
        clearPorts();
        super.setRemoved();
    }
    abstract static class NativePort implements IItemHandler, IFluidHandler, IEnergyStorage {
        void invalidate() { /* Lease validity is checked again on every operation. */ }
    }

    public Object capability(Object kind, Direction face) {
        if (kind == Capabilities.ItemHandler.BLOCK) return resolve((ZoneProxyBlockEntity)this, face, ProxyBlockFlags.CAP_ITEM);
        if (kind == Capabilities.FluidHandler.BLOCK) return resolve((ZoneProxyBlockEntity)this, face, ProxyBlockFlags.CAP_FLUID);
        if (kind == Capabilities.EnergyStorage.BLOCK) return resolve((ZoneProxyBlockEntity)this, face, ProxyBlockFlags.CAP_ENERGY);
        return null;
    }

    static NativePort resolve(ZoneProxyBlockEntity tile, Direction face, int mask) {
        int side = face == null ? -1 : face.get3DDataValue();
        return tile.exposes(side, mask) ? tile.port(side) : null;
    }

    static final java.util.Set<net.minecraft.world.level.block.Block> registered =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    public static void register(RegisterCapabilitiesEvent event) {
        for (var block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            if (event.isBlockRegistered(Capabilities.ItemHandler.BLOCK, block)
                || event.isBlockRegistered(Capabilities.FluidHandler.BLOCK, block)
                || event.isBlockRegistered(Capabilities.EnergyStorage.BLOCK, block)) registered.add(block);
        }
        var proxy = Nexus.ZONE_PROXY_ENTITY.get();
        event.registerBlockEntity(Capabilities.ItemHandler.BLOCK, proxy,
            (tile, face) -> resolve(tile, face, ProxyBlockFlags.CAP_ITEM));
        event.registerBlockEntity(Capabilities.FluidHandler.BLOCK, proxy,
            (tile, face) -> resolve(tile, face, ProxyBlockFlags.CAP_FLUID));
        event.registerBlockEntity(Capabilities.EnergyStorage.BLOCK, proxy,
            (tile, face) -> resolve(tile, face, ProxyBlockFlags.CAP_ENERGY));
    }
}
