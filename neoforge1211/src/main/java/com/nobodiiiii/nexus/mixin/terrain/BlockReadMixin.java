package com.nobodiiiii.nexus.mixin.terrain;

import com.nobodiiiii.nexus.ModernTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Check the original absolute address before any inlined chunk lookup or empty-section test. */
@Mixin(value = {Level.class, LevelChunk.class}, remap = false)
abstract class BlockReadMixin {
    @Inject(method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
        at = @At("HEAD"), cancellable = true)
    private void nexus$block(BlockPos pos, CallbackInfoReturnable<BlockState> result) {
        var state = ModernTerrain.block(this, pos);
        if (state != null) result.setReturnValue(state);
    }
}
