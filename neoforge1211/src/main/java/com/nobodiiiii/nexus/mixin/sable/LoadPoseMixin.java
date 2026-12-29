package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.storage.serialization.SubLevelSerializer", remap=false)
abstract class LoadPoseMixin {
    @WrapOperation(method="fullyLoad",at=@At(value="INVOKE",target=
        "Ldev/ryanhcode/sable/sublevel/plot/ServerLevelPlot;load(Lnet/minecraft/nbt/CompoundTag;)V"))
    private static void nexus$bounds(@Coerce Object plot,CompoundTag tag,Operation<Void> original,
                                     @Local(argsOnly=true) ServerLevel level) {
        original.call(plot,tag);
        SableStorage.loadedBounds(level,plot);
    }

    @WrapOperation(method="serialize",at=@At(value="INVOKE",target=
        "Ldev/ryanhcode/sable/api/physics/mass/MassTracker;getCenterOfMass()Lorg/joml/Vector3dc;"))
    private static Vector3dc nexus$saveCenter(@Coerce Object tracker,Operation<Vector3dc> original) {
        return SableStorage.saveCenter(tracker,original.call(tracker));
    }

    @WrapOperation(method="fullyLoad", at=@At(value="INVOKE", target=
        "Ldev/ryanhcode/sable/api/physics/PhysicsPipeline;teleport(" +
        "Ldev/ryanhcode/sable/api/physics/PhysicsPipelineBody;Lorg/joml/Vector3dc;Lorg/joml/Quaterniondc;)V"))
    private static void nexus$load(@Coerce Object pipeline,@Coerce Object body,Vector3dc position,
                                   Quaterniondc orientation,Operation<Void> original,
                                   @Local(argsOnly=true) ServerLevel level) {
        original.call(pipeline,body,SableStorage.loadedCenter(level,body,position),orientation);
    }
}
