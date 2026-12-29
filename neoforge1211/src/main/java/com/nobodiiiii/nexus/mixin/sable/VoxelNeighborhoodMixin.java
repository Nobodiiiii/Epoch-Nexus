package com.nobodiiiii.nexus.mixin.sable;

import com.nobodiiiii.nexus.SableVoxels;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.physics.chunk.VoxelNeighborhoodState",remap=false)
abstract class VoxelNeighborhoodMixin {
    @Inject(method="isSolid",at=@At("HEAD"),cancellable=true)
    private static void nexus$solid(BlockGetter access,BlockPos pos,BlockState state,CallbackInfoReturnable<Boolean> result) {
        var shape=SableVoxels.shape(access,pos,state);
        if (shape!=null) result.setReturnValue(!shape.isEmpty());
    }

    @Inject(method="isFullBlock",at=@At("HEAD"),cancellable=true)
    private static void nexus$full(BlockGetter access,BlockPos pos,BlockState state,CallbackInfoReturnable<Boolean> result) {
        var shape=SableVoxels.shape(access,pos,state);
        if (shape!=null) result.setReturnValue(Block.isShapeFullBlock(shape));
    }
}
