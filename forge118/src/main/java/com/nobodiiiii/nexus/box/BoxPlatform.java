package com.nobodiiiii.nexus.box;

import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import com.nobodiiiii.nexus.ModernPick;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraft.world.level.material.Material;
import net.minecraftforge.energy.CapabilityEnergy;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.items.CapabilityItemHandler;

final class BoxPlatform {
    static net.minecraft.network.chat.MutableComponent translate(String key) {
        return new net.minecraft.network.chat.TranslatableComponent(key);
    }

    static abstract class PickTarget extends Block {
        PickTarget(BlockBehaviour.Properties properties) { super(properties); }

        @Override public ItemStack getCloneItemStack(BlockState state,HitResult hit,BlockGetter level,BlockPos pos,Player player) {
            return ModernPick.block(level,pos,true,hit,player);
        }

        @Override public ItemStack getCloneItemStack(BlockGetter level,BlockPos pos,BlockState state) {
            return ModernPick.block(level,pos,false,null,null);
        }
    }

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
    private BoxPlatform() {}
}
