package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.passive.EntitySheep;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.util.DamageSource;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import java.util.UUID;

import static com.nobodiiiii.nexus.NativeTerrainFixture.check;

/** Capture actual 1.12 damage before the target performs world-side effects. */
final class NativeAttackAudit extends WorldServer {
    private NativeAttackAudit() { super(null,null,null,0,null); }
    @Override public BlockPos getSpawnPoint() { return BlockPos.ORIGIN; }
    @Override public void playSound(EntityPlayer p,double x,double y,double z,SoundEvent event,SoundCategory source,float volume,float pitch) {}

    private static final class Target extends EntitySheep {
        float damage;
        Target(WorldServer level) { super(level); }
        @Override public boolean attackEntityFrom(DamageSource source, float amount) { damage = amount; return false; }
    }

    static void verify() throws Exception {
        WorldServer level = (WorldServer)NativeTerrainFixture.allocate(NativeAttackAudit.class);
        java.lang.reflect.Field provider = net.minecraft.world.World.class.getDeclaredField("provider");
        provider.setAccessible(true);
        provider.set(level,new net.minecraft.world.WorldProviderSurface());
        EntityPlayer player = new EntityPlayer(level,new GameProfile(UUID.randomUUID(),"NexusAudit")) {
            @Override public boolean isSpectator() { return false; }
            @Override public boolean isCreative() { return false; }
        };
        Target sheep = new Target(level);
        ZoneAttack clock = NativeAttack.CLOCK;
        clock.recover(player,40);
        player.attackTargetEntityWithCurrentItem(sheep);
        float local = sheep.damage;
        check(local==1 && clock.elapsed(player)==0,"Ordinary empty hand");
        player.attackTargetEntityWithCurrentItem(sheep);
        float cold = sheep.damage;
        check(cold>0 && cold<local,"Frozen observer reproduced");
        for (int n=0;n<8;n++) {
            sheep.damage = 0;
            check(NativeAttack.hit(player,sheep,40) && sheep.damage==local && clock.elapsed(player)==0,"Charged borrowed hit");
        }
        check(NativeAttack.hit(player,sheep,0) && sheep.damage==cold,"Rapid hit bypassed vanilla recharge");
        ItemStack stack = new ItemStack(Items.IRON_SWORD);
        player.inventory.setInventorySlotContents(0,stack);
        for (int ticks : new int[]{0,4,40}) {
            player.getAttributeMap().applyAttributeModifiers(stack.getAttributeModifiers(EntityEquipmentSlot.MAINHAND));
            clock.recover(player,ticks);
            player.attackTargetEntityWithCurrentItem(sheep);
            float equipped = sheep.damage;
            player.getAttributeMap().removeAttributeModifiers(stack.getAttributeModifiers(EntityEquipmentSlot.MAINHAND));
            clock.recover(player,17);
            sheep.damage = 0;
            check(NativeAttack.hit(player,sheep,ticks) && sheep.damage==equipped && equipped>local,"Borrowed item modifiers");
            check(player.getEntityAttribute(SharedMonsterAttributes.ATTACK_DAMAGE).getAttributeValue()==1
                && clock.elapsed(player)==17,"Leaked proxy state");
        }
        System.out.println("PASS 1.12.2 native sheep damage, local="+local+" frozen="+cold+" charged="+local+
            " equipped="+sheep.damage+" and native rapid hits");
    }
}
