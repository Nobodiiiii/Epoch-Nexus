package com.nobodiiiii.nexus;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import com.mojang.serialization.Lifecycle;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.level.Level;
import java.util.List;
import java.util.Map;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.core.Holder;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageSources;

/** Detached native attack fixture. The attack's sound has no connected players to notify. */
final class AttackTestLevel extends ServerLevel {
    private static final class Sources extends DamageSources {
        private Sources() { super(null); }
        @Override public DamageSource playerAttack(Player player) {
            return new DamageSource(Holder.direct(new DamageType("player",.1f)),player);
        }
    }
    private Sources sources;
    @Override public DamageSources damageSources() {
        try {
            if (sources == null) sources = NativeProjectileTest.allocate(Sources.class);
            return sources;
        } catch (ReflectiveOperationException failed) { throw new AssertionError(failed); }
    }
    private AttackTestLevel() { super(null,null,null,null,null,null,null,false,0L,java.util.List.of(),false,null); }
    @Override public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
        return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
    }
    @Override public long getGameTime() { return 20; }
    @Override public void broadcastEntityEvent(Entity entity,byte event) {}
    @Override public void broadcastDamageEvent(Entity entity,DamageSource source) {}
    DamageSource control(LivingEntity entity)throws Exception {
        var types=new MappedRegistry<DamageType>(Registries.DAMAGE_TYPE,Lifecycle.stable());
        Registry.register(types,DamageTypes.MOB_ATTACK,new DamageType("mob",.1f));
        Registry.register(types,DamageTypes.ARROW,new DamageType("arrow",.1f));
        types.freeze();
        types.bindTags(Map.of(DamageTypeTags.IS_PROJECTILE,List.of(types.getHolderOrThrow(DamageTypes.ARROW))));
        var access=Level.class.getDeclaredField("registryAccess");
        access.setAccessible(true);
        access.set(this,new RegistryAccess.ImmutableRegistryAccess(List.of(types)));
        return new DamageSource(types.getHolderOrThrow(DamageTypes.MOB_ATTACK),entity);
    }
    @Override public void playSound(Player p, double x, double y, double z, SoundEvent event, SoundSource source,
                                    float volume, float pitch) {}
}
