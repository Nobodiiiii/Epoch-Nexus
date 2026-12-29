package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.nobodiiiii.nexus.SableVoxels;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Function;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.physics.impl.rapier.collider.RapierVoxelColliderBakery",remap=false)
abstract class VoxelBakeryMixin implements SableVoxels.Bakery {
    @Unique private SableVoxels nexus$voxels;
    @Override public SableVoxels nexus$voxels() { return nexus$voxels; }

    @WrapOperation(method="<init>",at=@At(value="INVOKE",target=
        "Lnet/minecraft/Util;memoize(Ljava/util/function/Function;)Ljava/util/function/Function;"))
    private Function<BlockState,Object> nexus$memoize(Function<BlockState,Object> build,
                                                      Operation<Function<BlockState,Object>> original) {
        nexus$voxels=new SableVoxels(build,original.call(build));
        return nexus$voxels::bake;
    }

    @ModifyExpressionValue(method="buildPhysicsDataForBlock",at=@At(value="INVOKE",target=
        "Lnet/minecraft/world/level/block/state/BlockState;getCollisionShape(Lnet/minecraft/world/level/BlockGetter;"+
        "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/phys/shapes/CollisionContext;)Lnet/minecraft/world/phys/shapes/VoxelShape;"))
    private VoxelShape nexus$collision(VoxelShape original) { return nexus$voxels.collision(original); }
}
