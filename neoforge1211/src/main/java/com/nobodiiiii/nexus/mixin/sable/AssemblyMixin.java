package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/** Sable has already selected the positions and allocated the new plot at this boundary. */
@Pseudo
@Mixin(targets="dev.ryanhcode.sable.api.SubLevelAssemblyHelper",remap=false)
abstract class AssemblyMixin {
    @WrapMethod(method="assembleBlocks",remap=false)
    @Coerce
    private static Object nexus$assemble(ServerLevel level, BlockPos anchor, Iterable<BlockPos> positions,
                                         @Coerce Object bounds, Operation<Object> original) {
        return SableStorage.assemble(level,anchor,positions,bounds,original);
    }

    @WrapOperation(method="assembleBlocks",at=@At(value="INVOKE",target=
        "Ldev/ryanhcode/sable/api/SubLevelAssemblyHelper;moveOtherStuff(Lnet/minecraft/server/level/ServerLevel;"+
        "Ldev/ryanhcode/sable/api/SubLevelAssemblyHelper$AssemblyTransform;Ljava/lang/Iterable;"+
        "Ldev/ryanhcode/sable/companion/math/BoundingBox3ic;)V"))
    private static void nexus$check(ServerLevel level,@Coerce Object transform,Iterable<BlockPos> positions,
                                    @Coerce Object bounds,Operation<Void> original,
                                    @Share("nexusMove") LocalRef<SableStorage.Plan> checked,
                                    @Local(argsOnly=true) BlockPos anchor) {
        checked.set(SableStorage.check(level,anchor,transform,positions));
        original.call(level,transform,positions,bounds);
    }

    @WrapOperation(method="assembleBlocks",at=@At(value="INVOKE",target=
        "Ldev/ryanhcode/sable/api/SubLevelAssemblyHelper;moveBlocks(Lnet/minecraft/server/level/ServerLevel;"+
        "Ldev/ryanhcode/sable/api/SubLevelAssemblyHelper$AssemblyTransform;Ljava/lang/Iterable;)V"))
    private static void nexus$commit(ServerLevel level,@Coerce Object transform,Iterable<BlockPos> positions,
                                     Operation<Void> original,@Share("nexusMove") LocalRef<SableStorage.Plan> checked) {
        var plan=checked.get();
        if (plan==null) original.call(level,transform,positions);
        else SableStorage.commit(level,transform,plan,original);
    }

    @WrapMethod(method="moveBlocks",remap=false)
    private static void nexus$move(ServerLevel level,@Coerce Object transform,Iterable<BlockPos> positions,
                                   Operation<Void> original) {
        SableStorage.move(level,transform,positions,original);
    }
}
