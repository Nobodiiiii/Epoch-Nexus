package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

/** Defer only automatic destruction during the initial material attachment.
 * Sable still evaluates the real mass and processes explicitly removed bodies. */
@Pseudo
@Mixin(targets="dev.ryanhcode.sable.api.sublevel.SubLevelContainer",remap=false)
abstract class SubLevelContainerMixin {
    @Shadow public abstract Level getLevel();

    @WrapOperation(method="processSubLevelRemovals()V",at=@At(value="INVOKE",
        target="Ldev/ryanhcode/sable/sublevel/plot/ServerLevelPlot;destroyAllBlocks()V"))
    private void nexus$destroy(@Coerce Object plot,Operation<Void> original) {
        if (!SableStorage.loadingPlot(getLevel(),this,plot)) original.call(plot);
    }

    @WrapOperation(method="processSubLevelRemovals()V",at=@At(value="INVOKE",
        target="Ldev/ryanhcode/sable/sublevel/ServerSubLevel;markRemoved()V"))
    private void nexus$remove(@Coerce Object body,Operation<Void> original) {
        if (!SableStorage.loadingBody(getLevel(),this,body)) original.call(body);
    }
}
