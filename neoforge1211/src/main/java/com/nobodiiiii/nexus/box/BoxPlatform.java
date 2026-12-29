package com.nobodiiiii.nexus.box;

import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import com.nobodiiiii.nexus.ModernPick;
import net.minecraft.world.level.material.PushReaction;

final class BoxPlatform {
    static net.minecraft.network.chat.MutableComponent translate(String key) {
        return net.minecraft.network.chat.Component.translatable(key);
    }

    static abstract class PickTarget extends Block {
        PickTarget(BlockBehaviour.Properties properties) { super(properties); }

        @Override public ItemStack getCloneItemStack(BlockState state,HitResult hit,LevelReader level,BlockPos pos,Player player) {
            return ModernPick.block(level,pos,true,hit,player);
        }

        @Override public ItemStack getCloneItemStack(LevelReader level,BlockPos pos,BlockState state) {
            return ModernPick.block(level,pos,false,null,null);
        }
    }

    static BlockBehaviour.Properties proxyProperties() { return BlockBehaviour.Properties.of().pushReaction(PushReaction.BLOCK).noLootTable(); }
    private static final java.util.function.Consumer<net.neoforged.neoforge.event.level.ChunkDataEvent.Load> LOAD =
        e -> BlockBoxChunkReceipts.load(e.getChunk(), e.getData());
    private static final java.util.function.Consumer<net.neoforged.neoforge.event.level.ChunkDataEvent.Save> SAVE =
        e -> BlockBoxChunkReceipts.save(e.getChunk(), e.getData());
    static void listenForReceipts() {
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(LOAD);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(SAVE);
    }
    static void stopListeningForReceipts() {
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.unregister(LOAD);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.unregister(SAVE);
    }
    private BoxPlatform() {}
}
