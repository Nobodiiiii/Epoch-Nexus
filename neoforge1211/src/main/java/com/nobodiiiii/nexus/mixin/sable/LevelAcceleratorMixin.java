package com.nobodiiiii.nexus.mixin.sable;

import com.nobodiiiii.nexus.SableStorage;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.ModernTerrain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.util.LevelAccelerator",remap=false)
abstract class LevelAcceleratorMixin implements MovingPlots.LevelView {
    @Shadow @Final private Level level;
    @Override public Level nexus$level() { return level; }

    @Inject(method="getBlockState(Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/core/BlockPos;)"+
        "Lnet/minecraft/world/level/block/state/BlockState;",at=@At("HEAD"),cancellable=true)
    private void nexus$spaceCell(LevelChunk chunk,BlockPos pos,CallbackInfoReturnable<BlockState> result) {
        var view=SableStorage.geometry(level,pos);
        if (view==null && chunk!=null) view=ModernTerrain.unboundBlock(chunk,pos);
        if (view!=null) result.setReturnValue(view);
    }
}
