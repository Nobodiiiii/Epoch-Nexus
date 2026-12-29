package com.nobodiiiii.nexus.mixin.sable;

import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder",remap=false)
abstract class PlotChunkHolderMixin {
    @Shadow public abstract LevelChunk getChunk();
    @Shadow public abstract void handleBlockChange(int x,int y,int z,BlockState before,BlockState after);

    // The holder's air -> occupied branch only expands its chunk-relative bounds.
    // Removal at any extreme runs buildBoundingBox again.
    @Inject(method="buildBoundingBox()V",at=@At("RETURN"))
    private void nexus$includeCells(CallbackInfo callback) {
        SableStorage.bounds(getChunk(),(pos,state) -> handleBlockChange(pos.getX()&15,pos.getY(),pos.getZ()&15,
            Blocks.AIR.defaultBlockState(),state));
    }
}
