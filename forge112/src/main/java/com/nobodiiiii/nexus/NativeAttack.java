package com.nobodiiiii.nexus;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;

final class NativeAttack {
    static final ZoneAttack CLOCK = new ZoneAttack(EntityLivingBase.class, "ticksSinceLastSwing","field_184617_aD",
        "handInventory","field_184630_bs", "armorArray","field_184631_bt");

    static boolean hit(EntityPlayer player, Entity target, int ticks) {
        net.minecraft.entity.ai.attributes.AbstractAttributeMap attributes = player.getAttributeMap();
        try (ZoneAttack.Scope use = CLOCK.borrow(player,ticks)) {
            for (EntityEquipmentSlot slot : EntityEquipmentSlot.values()) {
                boolean hand = slot.getSlotType() == EntityEquipmentSlot.Type.HAND;
                ItemStack old = (ItemStack)CLOCK.previous(player,hand,slot.getIndex());
                ItemStack next = player.getItemStackFromSlot(slot);
                if (ItemStack.areItemStacksEqual(old,next)) continue;
                use.equip(old.isEmpty() ? null : old.getAttributeModifiers(slot),
                    next.isEmpty() ? null : next.getAttributeModifiers(slot),
                    attributes::removeAttributeModifiers,attributes::applyAttributeModifiers);
            }
            return use.strike(() -> player.attackTargetEntityWithCurrentItem(target));
        }
    }

    private NativeAttack() {}
}
