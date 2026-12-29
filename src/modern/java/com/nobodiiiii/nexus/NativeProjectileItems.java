package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Keeps embedded potion items distinct from loose item entities. */
final class NativeProjectileItems {
    static boolean thrownPotion(WorldObjects.Actor actor) {
        return "minecraft:potion".equals(actor.type);
    }

    static void capture(WorldObjects.Actor actor, CompoundTag entity) {
        if (!entity.contains("Item", Tag.TAG_COMPOUND)) return;
        CompoundTag item = entity.getCompound("Item");
        if (!isThrowableItem(item)) return;
        try {
            actor.item = ItemTransfer.original(item).toString();
        } catch (Exception unavailable) {
            // The entity's authoritative native payload still contains the embedded item.
        }
    }

    static void apply(WorldObjects.Actor actor, ActorNbt view, CompoundTag target) throws Exception {
        if (Nexus.VERSION.equals(actor.version)) {
            if (target.contains("Item") && !isThrowableItem(target.getCompound("Item")))
                throw new IOException("Invalid native thrown potion item");
            return; // Retain native data, including the implicit splash potion.
        }
        if (view.item == null) throw new IOException("Missing portable thrown potion item");
        CompoundTag item = TagParser.parseTag(view.item);
        if (!isThrowableItem(item)) throw new IOException("Unavailable thrown potion item");
        CompoundTag projected = ItemTransfer.decode(item);
        if (!isThrowableItem(projected)) throw new IOException("Target cannot use the embedded potion");
        target.put("Item", projected);
    }

    static void verify(Entity entity, CompoundTag expected) throws Exception {
        if (!(entity instanceof ThrownPotion potion)) throw new IOException("Expected a native thrown potion");
        ItemStack stack = potion.getItem();
        CompoundTag savedItem = ModernPlatform.save(stack);
        if (!isThrowableItem(savedItem)) throw new IOException("Native projectile has no usable potion");
        PotionItemTransfer.verify(stack);
        if (expected.contains("Item", Tag.TAG_COMPOUND)) {
            CompoundTag required = ItemTransfer.original(expected.getCompound("Item"));
            CompoundTag actual = ItemTransfer.original(savedItem);
            if (!Nexus.preservesNbt(required, actual)) throw new IOException("Native projectile changed its potion item");
            // The native serializer omits the exact default splash item. The live getter
            // above proves that value, so the entity comparison can focus on other fields.
            expected.remove("Item");
        } else if (stack.getItem()!=Items.SPLASH_POTION || ModernPlatform.hasData(stack)) {
            throw new IOException("Native projectile changed its implicit potion item");
        }
    }

    private static boolean isThrowableItem(CompoundTag item) {
        String id = item.getString("id");
        return "minecraft:splash_potion".equals(id) || "minecraft:lingering_potion".equals(id);
    }
}
