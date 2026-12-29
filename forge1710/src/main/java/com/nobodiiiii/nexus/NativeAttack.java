package com.nobodiiiii.nexus;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;

final class NativeAttack {
    static final ZoneAttack CLOCK = new ZoneAttack(EntityLivingBase.class,null,null,
        "previousEquipment","field_82180_bT",null,null);

    static boolean hit(EntityPlayer player, Entity target, int ticks) {
        try (ZoneAttack.Scope use = CLOCK.borrow(player,ticks)) {
            for (int slot=0; slot<5; slot++) {
                ItemStack old = (ItemStack)CLOCK.previous(player,true,slot);
                ItemStack next = player.getEquipmentInSlot(slot);
                if (ItemStack.areItemStacksEqual(old,next)) continue;
                use.equip(old == null ? null : old.getAttributeModifiers(),
                    next == null ? null : next.getAttributeModifiers(),
                    player.getAttributeMap()::removeAttributeModifiers,player.getAttributeMap()::applyAttributeModifiers);
            }
            return use.strike(() -> player.attackTargetEntityWithCurrentItem(target));
        }
    }

    private NativeAttack() {}
}
