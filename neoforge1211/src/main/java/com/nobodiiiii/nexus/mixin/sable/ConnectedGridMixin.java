package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.nobodiiiii.nexus.SableStorage;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.ServerSubLevel",remap=false)
abstract class ConnectedGridMixin {
    @Shadow public abstract ServerLevel getLevel();

    @WrapOperation(method="tick",at=@At(value="INVOKE",
        target="Ldev/ryanhcode/sable/sublevel/plot/heat/SubLevelHeatMapManager;tick()V"))
    private void nexus$connectedGrid(@Coerce Object grid,Operation<Void> original) {
        if (SableStorage.connectedGridReady(getLevel(),this)) original.call(grid);
    }
}
