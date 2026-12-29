package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.nobodiiiii.nexus.SableStorage;
import com.nobodiiiii.nexus.SableTerrain;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.system.SubLevelPhysicsSystem", remap=false)
abstract class PhysicsSystemMixin {
    @Shadow public abstract ServerLevel getLevel();
    @Shadow public abstract boolean getPaused();
    @Unique private final SableTerrain nexus$terrain = new SableTerrain();

    @WrapOperation(method="recoverSubLevel(Ldev/ryanhcode/sable/sublevel/ServerSubLevel;)Z",
        at=@At(value="INVOKE",target="Lnet/minecraft/world/level/chunk/LevelChunkSection;hasOnlyAir()Z"))
    private boolean nexus$empty(LevelChunkSection storage,Operation<Boolean> original,
                                @Local net.minecraft.world.level.chunk.LevelChunk chunk) {
        if (!original.call(storage)) return false;
        LevelChunkSection[] sections = chunk.getSections();
        for (int index = 0; index < sections.length; index++) {
            if (sections[index] == storage) {
                return !SableStorage.hasCells(getLevel(),
                    SectionPos.of(chunk.getPos(),chunk.getSectionYFromSectionIndex(index)));
            }
        }
        return true;
    }

    // Preserve the previous pose used by Sable's velocity prediction until this step can run.
    @Inject(method="tick", at=@At(value="INVOKE", shift=At.Shift.AFTER,
        target="Ldev/ryanhcode/sable/sublevel/system/ticket/PhysicsChunkTicketManager;update(" +
            "Lnet/minecraft/server/level/ServerLevel;Ldev/ryanhcode/sable/api/sublevel/ServerSubLevelContainer;" +
            "Ldev/ryanhcode/sable/sublevel/system/SubLevelPhysicsSystem;Ldev/ryanhcode/sable/api/physics/PhysicsPipeline;D)V"),
        cancellable=true)
    private void nexus$beforeStep(CallbackInfo callback) {
        if (!nexus$terrain.prepare(getLevel(),this,getPaused())) callback.cancel();
    }

    @Inject(method="handleBlockChange", at=@At("RETURN"))
    private void nexus$nativeChange(SectionPos pos, LevelChunkSection storage, int x, int y, int z,
                                    BlockState oldState, BlockState newState, CallbackInfo callback) {
        nexus$terrain.changed(pos,x,y,z);
    }
}
