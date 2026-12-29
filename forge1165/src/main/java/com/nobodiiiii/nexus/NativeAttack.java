package com.nobodiiiii.nexus;

import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.inventory.EquipmentSlotType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;

final class NativeAttack {
    static final ZoneAttack CLOCK = new ZoneAttack(LivingEntity.class, "attackStrengthTicker","field_184617_aD",
        "lastHandItemStacks","field_184630_bs", "lastArmorItemStacks","field_184631_bt");

    static boolean hit(PlayerEntity player, Entity target, int ticks) {
        net.minecraft.entity.ai.attributes.AttributeModifierManager attributes = player.getAttributes();
        try (ZoneAttack.Scope use = CLOCK.borrow(player,ticks)) {
            for (EquipmentSlotType slot : EquipmentSlotType.values()) {
                boolean hand = slot.getType() == EquipmentSlotType.Group.HAND;
                ItemStack old = (ItemStack)CLOCK.previous(player,hand,slot.getIndex());
                ItemStack next = player.getItemBySlot(slot);
                if (ItemStack.matches(old,next)) continue;
                use.equip(old.isEmpty() ? null : old.getAttributeModifiers(slot),
                    next.isEmpty() ? null : next.getAttributeModifiers(slot),
                    attributes::removeAttributeModifiers,attributes::addTransientAttributeModifiers);
            }
            return use.strike(() -> player.attack(target));
        }
    }

    private NativeAttack() {}
}
