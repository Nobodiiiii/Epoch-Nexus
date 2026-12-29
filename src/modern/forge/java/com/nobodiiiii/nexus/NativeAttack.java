package com.nobodiiiii.nexus;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

final class NativeAttack {
    static final ZoneAttack CLOCK = new ZoneAttack(LivingEntity.class, "attackStrengthTicker","f_20922_",
        "lastHandItemStacks","f_20946_", "lastArmorItemStacks","f_20947_");

    static boolean hit(Player player, Entity target, int ticks) {
        var attributes = player.getAttributes();
        try (var use = CLOCK.borrow(player,ticks)) {
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                boolean hand = slot.getType() == EquipmentSlot.Type.HAND;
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
