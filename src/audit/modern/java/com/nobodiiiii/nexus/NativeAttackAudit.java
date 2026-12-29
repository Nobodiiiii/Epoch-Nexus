package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import java.util.UUID;

import static com.nobodiiiii.nexus.NativeTerrainFixture.check;

/** Measure what vanilla passes to the sheep's damage callback, without running a server or ticking a player. */
final class NativeAttackAudit {
    private static final class Target extends Sheep {
        float damage;
        Target(ServerLevel level) { super(EntityType.SHEEP,level); }
        @Override public boolean hurt(DamageSource source, float amount) { damage = amount; return false; }
    }

    static void verify() throws Exception {
        var level = NativeProjectileTest.allocate(AttackTestLevel.class);
        ProjectileFixturePlatform.initLevel(level);
        var player = new Player(level,BlockPos.ZERO,0,new GameProfile(UUID.randomUUID(),"NexusAudit")) {
            @Override public boolean isSpectator() { return false; }
            @Override public boolean isCreative() { return false; }
        };
        var sheep = new Target(level);
        new net.minecraftforge.event.entity.living.LivingEvent(player).getListenerList();
        new net.minecraftforge.event.entity.player.PlayerEvent(player).getListenerList();
        new net.minecraftforge.event.entity.player.AttackEntityEvent(player,sheep).getListenerList();
        var clock = NativeAttack.CLOCK;
        AttackClockAudit.run(player,false);
        clock.recover(player,40);
        player.attack(sheep);
        float local = sheep.damage;
        check(local == 1 && clock.elapsed(player)==0,"Ordinary empty hand");
        player.attack(sheep);
        float cold = sheep.damage;
        check(cold > 0 && cold < local,"Frozen observer reproduced");
        for (int n=0; n<8; n++) {
            sheep.damage = 0;
            check(NativeAttack.hit(player,sheep,40) && sheep.damage==local && clock.elapsed(player)==0,"Charged borrowed hit");
        }
        check(NativeAttack.hit(player,sheep,0) && sheep.damage==cold,"Rapid hit bypassed vanilla recharge");
        var stack = new ItemStack(Items.IRON_SWORD);
        player.getInventory().setItem(0,stack);
        var attributes = player.getAttributes();
        var mods = stack.getAttributeModifiers(EquipmentSlot.MAINHAND);
        for (int ticks : new int[]{0,4,40}) {
            attributes.addTransientAttributeModifiers(mods);
            clock.recover(player,ticks);
            player.attack(sheep);
            float equipped = sheep.damage;
            attributes.removeAttributeModifiers(mods);
            clock.recover(player,17);
            sheep.damage = 0;
            check(NativeAttack.hit(player,sheep,ticks) && sheep.damage==equipped && equipped>local,"Borrowed item modifiers");
            check(player.getAttributeValue(Attributes.ATTACK_DAMAGE)==1 && clock.elapsed(player)==17,"Leaked proxy state");
        }
        System.out.println("PASS " + Nexus.VERSION + " native sheep damage, local="+local+" frozen="+cold+
            " charged="+local+" equipped="+sheep.damage+" and native rapid hits");
    }
}
