package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.nobodiiiii.nexus.SableVoxels;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** A rebuild must select the same material as the incremental mass update. */
@Pseudo
@Mixin(targets="dev.ryanhcode.sable.api.physics.mass.MassTracker",remap=false)
abstract class MassTrackerMixin {
    @WrapOperation(method="build",at=@At(value="INVOKE",target=
        "Lnet/minecraft/world/level/BlockGetter;getBlockState(Lnet/minecraft/core/BlockPos;)"+
        "Lnet/minecraft/world/level/block/state/BlockState;"),require=2)
    private static BlockState nexus$material(BlockGetter getter,BlockPos pos,Operation<BlockState> original) {
        return SableVoxels.material(getter,pos,original.call(getter,pos));
    }
}
