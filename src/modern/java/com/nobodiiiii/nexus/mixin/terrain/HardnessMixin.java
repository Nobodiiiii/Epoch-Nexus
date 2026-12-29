package com.nobodiiiii.nexus.mixin.terrain;

import com.nobodiiiii.nexus.ModernTerrain;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A geometry view cannot supply the physical hardness of the underlying material. */
@Mixin(value=BlockBehaviour.BlockStateBase.class,remap=false)
abstract class HardnessMixin {
    // Forge production uses SRG, Forge development and NeoForge use Mojang names.
    @Inject(method={"getDestroySpeed","m_60800_"},at=@At("HEAD"),cancellable=true,require=1,allow=1)
    private void nexus$hardness(BlockGetter world,BlockPos pos,CallbackInfoReturnable<Float> result) {
        if (!(((BlockState)(Object)this).getBlock() instanceof ZoneProxyBlock)) return;
        int bits=ModernTerrain.destroySpeed(world,pos);
        if (bits!=-1) result.setReturnValue(Float.intBitsToFloat(bits));
    }
}
