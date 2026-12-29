package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.plot.heat.SubLevelHeatMapManager",remap=false)
abstract class HeatMapSplitMixin {
    @WrapOperation(method="split()V",at=@At(value="INVOKE",target=
        "Ldev/ryanhcode/sable/api/SubLevelAssemblyHelper;assembleBlocks(Lnet/minecraft/server/level/ServerLevel;"+
        "Lnet/minecraft/core/BlockPos;Ljava/lang/Iterable;Ldev/ryanhcode/sable/companion/math/BoundingBox3ic;)"+
        "Ldev/ryanhcode/sable/sublevel/ServerSubLevel;"))
    @Coerce
    private Object nexus$checkSplit(ServerLevel level,BlockPos anchor,Iterable<BlockPos> cells,@Coerce Object bounds,
                                    Operation<Object> original,@Cancellable CallbackInfo callback) {
        var body=original.call(level,anchor,cells,bounds);
        if (body==null) {
            SableStorage.splitRefused(anchor);
            callback.cancel();
        }
        return body;
    }
}
