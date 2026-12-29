package com.nobodiiiii.nexus;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;

/** Detached native attack fixture. The attack's sound has no connected players to notify. */
final class AttackTestLevel extends ServerLevel {
    private AttackTestLevel() { super(null,null,null,null,null,null,null,null,false,0L,java.util.List.of(),false); }
    @Override public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
        return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
    }
    @Override public long getGameTime() { return 20; }
    @Override public void broadcastEntityEvent(Entity entity,byte event) {}
    DamageSource control(LivingEntity entity) { return DamageSource.mobAttack(entity); }
    @Override public void playSound(Player p, double x, double y, double z, SoundEvent event, SoundSource source,
                                    float volume, float pitch) {}
}
