package com.nobodiiiii.nexus.mixin.terrain;

import com.nobodiiiii.nexus.ModernTerrain;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = LevelChunk.class, remap = false)
abstract class ChunkFluidReadMixin {
    @Inject(method = "getFluidState(III)Lnet/minecraft/world/level/material/FluidState;",
        at = @At("HEAD"), cancellable = true)
    private void nexus$fluid(int x, int y, int z, CallbackInfoReturnable<FluidState> result) {
        var fluid = ModernTerrain.chunkLiquid(this, x, y, z);
        if (fluid != null) result.setReturnValue(fluid);
    }
}
