package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.nobodiiiii.nexus.SablePlots;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Operate on the result of Sable's native clip, never on its individual
 * grid traversals or distance comparisons. */
@Mixin(value=BlockGetter.class,priority=900,remap=false)
interface BlockGetterMixin {
    @ModifyReturnValue(method="clip(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;",
        at=@At("RETURN"),remap=false)
    private BlockHitResult nexus$worldHit(BlockHitResult result,ClipContext context) {
        return SablePlots.worldHit((BlockGetter)this,context,result);
    }
}
