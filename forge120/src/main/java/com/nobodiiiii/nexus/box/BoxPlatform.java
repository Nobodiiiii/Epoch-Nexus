package com.nobodiiiii.nexus.box;

import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraft.world.level.material.PushReaction;
import net.minecraftforge.common.capabilities.ForgeCapabilities;

final class BoxPlatform {
    static Capability<IItemHandler> items() { return ForgeCapabilities.ITEM_HANDLER; }
    static Capability<IFluidHandler> fluids() { return ForgeCapabilities.FLUID_HANDLER; }
    static Capability<IEnergyStorage> energy() { return ForgeCapabilities.ENERGY; }
    static BlockBehaviour.Properties proxyProperties() { return BlockBehaviour.Properties.of().pushReaction(PushReaction.BLOCK).noLootTable(); }
    private static final java.util.function.Consumer<net.minecraftforge.event.level.ChunkDataEvent.Load> LOAD =
        e -> BlockBoxChunkReceipts.load(e.getChunk(), e.getData());
    private static final java.util.function.Consumer<net.minecraftforge.event.level.ChunkDataEvent.Save> SAVE =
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
        var type = net.minecraftforge.registries.ForgeRegistries.BLOCK_ENTITY_TYPES.getKey(tile.getType());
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
