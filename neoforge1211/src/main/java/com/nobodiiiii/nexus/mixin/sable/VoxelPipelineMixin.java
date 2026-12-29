package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.nobodiiiii.nexus.SableVoxels;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.physics.impl.rapier.RapierPhysicsPipeline",remap=false)
abstract class VoxelPipelineMixin {
    @Shadow @Final private ServerLevel level;
    @WrapOperation(method="handleChunkSectionAddition(Lnet/minecraft/world/level/chunk/LevelChunkSection;IIIZ)V",
        at=@At(value="INVOKE",target="Lnet/minecraft/world/level/chunk/LevelChunkSection;hasOnlyAir()Z"))
    private boolean nexus$empty(net.minecraft.world.level.chunk.LevelChunkSection storage,Operation<Boolean> original,
                                @Local net.minecraft.core.SectionPos section) {
        return original.call(storage) && !com.nobodiiiii.nexus.SableStorage.hasCells(level,section);
    }

    private static final String BAKE="Ldev/ryanhcode/sable/physics/impl/rapier/collider/RapierVoxelColliderBakery;"+
        "getPhysicsDataForBlock(Lnet/minecraft/world/level/block/state/BlockState;)"+
        "Ldev/ryanhcode/sable/physics/impl/rapier/collider/RapierVoxelColliderData;";

    @WrapOperation(method="handleChunkSectionAddition",at=@At(value="INVOKE",target=BAKE))
    @Coerce
    private Object nexus$section(@Coerce Object bakery,BlockState state,Operation<Object> original,
                                 @Local(ordinal=0) BlockPos pos) {
        return SableVoxels.at(level,pos,bakery,state,original);
    }

    @WrapOperation(method="handleBlockChange",at=@At(value="INVOKE",target=BAKE,ordinal=0))
    @Coerce
    private Object nexus$neighbor(@Coerce Object bakery,BlockState state,Operation<Object> original,
                                  @Local(ordinal=1) BlockPos neighbor) {
        return SableVoxels.at(level,neighbor,bakery,state,original);
    }

    @WrapOperation(method="handleBlockChange",at=@At(value="INVOKE",target=BAKE,ordinal=1))
    @Coerce
    private Object nexus$cell(@Coerce Object bakery,BlockState state,Operation<Object> original,
                              @Local(ordinal=0) BlockPos pos) {
        return SableVoxels.at(level,pos,bakery,state,original);
    }
}
