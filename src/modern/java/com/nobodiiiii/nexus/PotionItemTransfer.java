package com.nobodiiiii.nexus;

import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraftforge.registries.ForgeRegistries;

/** Checks the live potion metadata consumed by the target's vanilla readers. */
final class PotionItemTransfer {
    static void verify(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        if (tag == null) return;
        if (tag.contains("Potion")) {
            ResourceLocation id = ResourceLocation.tryParse(tag.getString("Potion"));
            if (id == null || !ForgeRegistries.POTIONS.containsKey(id)
                    || PotionUtils.getPotion(stack) != ForgeRegistries.POTIONS.getValue(id)) {
                throw new IllegalArgumentException("Unrecognized native potion " + tag.getString("Potion"));
            }
        }
        if (tag.contains("CustomPotionColor") && (!tag.contains("CustomPotionColor", Tag.TAG_ANY_NUMERIC)
                || PotionUtils.getColor(stack) != tag.getInt("CustomPotionColor"))) {
            throw new IllegalArgumentException("Native potion did not retain its color");
        }
        if (!tag.contains("CustomPotionEffects")) return;
        ListTag expected = tag.getList("CustomPotionEffects", Tag.TAG_COMPOUND);
        if (!(tag.get("CustomPotionEffects") instanceof ListTag list) || list.size() != expected.size()) {
            throw new IllegalArgumentException("Invalid native custom potion effect list");
        }
        List<MobEffectInstance> observed = PotionUtils.getCustomEffects(stack);
        if (observed.size() != expected.size()) throw new IllegalArgumentException("Native potion omitted an effect");
        for (int index = 0; index < expected.size(); index++) {
            CompoundTag original = expected.getCompound(index);
            MobEffectInstance actual = observed.get(index);
            if (!original.contains("Id", Tag.TAG_ANY_NUMERIC)) {
                throw new IllegalArgumentException("Missing native potion effect ID");
            }
            verifyEffect(original, actual.save(new CompoundTag()), actual.getEffect());
        }
    }

    private static void verifyEffect(CompoundTag expected, CompoundTag observed, MobEffect effect) {
        if (expected.contains("Id") && (!expected.contains("Id", Tag.TAG_ANY_NUMERIC)
                || expected.getInt("Id") != MobEffect.getId(effect))) {
            throw new IllegalArgumentException("Native potion effect resolved to a different numeric ID");
        }
        if (expected.contains("forge:id")) {
            ResourceLocation id = ForgeRegistries.MOB_EFFECTS.getKey(effect);
            if (id == null || !id.toString().equals(expected.getString("forge:id"))) {
                throw new IllegalArgumentException("Native potion effect resolved to a different registry ID");
            }
        }

        CompoundTag fields = expected.copy();
        fields.remove("Id");
        fields.remove("forge:id");
        if (fields.contains("HiddenEffect", Tag.TAG_COMPOUND)) {
            if (!observed.contains("HiddenEffect", Tag.TAG_COMPOUND)) {
                throw new IllegalArgumentException("Native potion omitted a hidden effect");
            }
            // Vanilla applies the parent effect type to every hidden effect in the chain.
            verifyEffect(fields.getCompound("HiddenEffect"), observed.getCompound("HiddenEffect"), effect);
            fields.remove("HiddenEffect");
        }
        if (!Nexus.preservesNbt(fields, observed)) {
            throw new IllegalArgumentException("Native potion discarded effect metadata");
        }
    }
}
