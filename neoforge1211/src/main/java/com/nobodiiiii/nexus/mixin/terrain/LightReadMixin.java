package com.nobodiiiii.nexus.mixin.terrain;

import com.nobodiiiii.nexus.ModernTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Query the owner before the final light-engine selection on this platform. */
@Mixin(value = BlockAndTintGetter.class, remap = false)
public interface LightReadMixin {
    @Inject(method = "getBrightness", at = @At("HEAD"), cancellable = true)
    private void nexus$brightness(LightLayer layer, BlockPos pos, CallbackInfoReturnable<Integer> result) {
        int value = ModernTerrain.brightness(this,layer,pos);
        if (value >= 0) result.setReturnValue(value);
    }

    @Inject(method = "getRawBrightness", at = @At("HEAD"), cancellable = true)
    private void nexus$rawBrightness(BlockPos pos, int darken, CallbackInfoReturnable<Integer> result) {
        int value = ModernTerrain.rawBrightness(this,pos,darken);
        if (value >= 0) result.setReturnValue(value);
    }
}
