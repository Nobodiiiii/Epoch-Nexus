package com.nobodiiiii.nexus.box;

import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraft.world.level.material.Material;
import net.minecraftforge.energy.CapabilityEnergy;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.items.CapabilityItemHandler;

final class BoxPlatform {
    static Capability<IItemHandler> items() { return CapabilityItemHandler.ITEM_HANDLER_CAPABILITY; }
    static Capability<IFluidHandler> fluids() { return CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY; }
    static Capability<IEnergyStorage> energy() { return CapabilityEnergy.ENERGY; }
    static BlockBehaviour.Properties proxyProperties() { return BlockBehaviour.Properties.of(Material.GLASS).noDrops(); }
    private static final java.util.function.Consumer<net.minecraftforge.event.world.ChunkDataEvent.Load> LOAD =
        e -> BlockBoxChunkReceipts.load(e.getChunk(), e.getData());
    private static final java.util.function.Consumer<net.minecraftforge.event.world.ChunkDataEvent.Save> SAVE =
        e -> BlockBoxChunkReceipts.save(e.getChunk(), e.getData());
    static void listenForReceipts() {
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(LOAD);
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener(SAVE);
    }
    static void stopListeningForReceipts() {
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(LOAD);
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.unregister(SAVE);
    }
    static boolean atomicStorage(net.minecraft.world.level.block.entity.BlockEntity tile) {
        if (tile == null) return false;
        if (tile instanceof BlockBoxCapabilityBridge.SameChunkCapabilities) return true;
        var type = net.minecraftforge.registries.ForgeRegistries.BLOCK_ENTITIES.getKey(tile.getType());
        if (type == null) return false;
        if (tile instanceof net.minecraft.world.level.block.entity.BaseContainerBlockEntity && type.getNamespace().equals("minecraft")) {
            var state = tile.getBlockState();
            return !state.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)
                || state.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == net.minecraft.world.level.block.state.properties.ChestType.SINGLE;
        }
        return java.util.Arrays.stream(System.getProperty("nexus.box.atomicCapabilityTypes", "").split(","))
            .map(String::trim).anyMatch(type.toString()::equals);
    }

    private BoxPlatform() {}
}
