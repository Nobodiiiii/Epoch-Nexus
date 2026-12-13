package com.nobodiiiii.nexus;

import java.util.List;
import java.util.StringJoiner;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraftforge.registries.ForgeRegistries;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

public final class PotionItemTest {
    private static final String EFFECTS = "CustomPotionEffects";
    private static final String FACTOR = "FactorCalculationData";
    private static final int COLOR = 0x6F22F2;
    private static final boolean NEWEST = Nexus.VERSION.equals("1.20.1");

    public static void main(String[] args) throws Exception {
        RegistryAudit.bootstrap();
        UnknownNbtPlatform.registerUnavailableItem();
        registryDenominator();
        nativePotionEdits();
        unsupportedMetadata();
        newerFields();
        System.out.println("PASS " + Nexus.VERSION + " native potion forms, custom effects and live edits");
    }

    private static void registryDenominator() throws Exception {
        int potions = 0;
        for (ResourceLocation id : ForgeRegistries.POTIONS.getKeys()) {
            if (!"minecraft".equals(id.getNamespace())) continue;
            ItemStack stack = load(potion("minecraft:potion", id.toString()));
            check(PotionUtils.getPotion(stack) == ForgeRegistries.POTIONS.getValue(id), "Native base potion changed " + id);
            StringJoiner profile = new StringJoiner(",", "[", "]");
            for (MobEffectInstance effect : PotionUtils.getMobEffects(stack)) {
                profile.add(ForgeRegistries.MOB_EFFECTS.getKey(effect.getEffect()) + "/" + effect.getDuration()
                        + "/" + effect.getAmplifier() + "/" + effect.isAmbient() + "/"
                        + effect.isVisible() + "/" + effect.showIcon());
            }
            System.out.println("POTION_PROFILE " + id + " " + profile);
            potions++;
        }
        int effects = 0;
        for (ResourceLocation id : ForgeRegistries.MOB_EFFECTS.getKeys()) {
            if (!"minecraft".equals(id.getNamespace())) continue;
            CompoundTag item = potion("minecraft:potion", "minecraft:water");
            setEffect(item.getCompound("tag"), effect(id.toString(), 83));
            ItemStack stack = load(item);
            MobEffectInstance observed = onlyEffect(stack);
            check(observed.getEffect() == ForgeRegistries.MOB_EFFECTS.getValue(id) && observed.getDuration() == 83,
                    "Native effect did not match the registry " + id);
            CompoundTag encoded = stack.getTag().getList(EFFECTS, Tag.TAG_COMPOUND).getCompound(0);
            check(encoded.contains("Id", NEWEST ? Tag.TAG_INT : Tag.TAG_BYTE), "Bad native effect ID width");
            effects++;
        }
        check(potions == 43 && effects == (NEWEST ? 33 : 32), "Incomplete vanilla potion or effect registry");
        System.out.printf("%s native registry: %d potions and %d effects%n", Nexus.VERSION, potions, effects);
    }

    private static void nativePotionEdits() throws Exception {
        for (String form : List.of("potion", "splash_potion", "lingering_potion", "tipped_arrow")) {
            CompoundTag item = potion("minecraft:" + form, "minecraft:strong_healing");
            CompoundTag details = item.getCompound("tag");
            CompoundTag effect = effect("minecraft:speed", 80);
            effect.putByte("Id", (byte) 1);
            effect.putString("forge:id", "minecraft:speed");
            effect.putBoolean("Ambient", true);
            effect.putBoolean("ShowParticles", false);
            effect.putBoolean("ShowIcon", true);
            effect.put("HiddenEffect", effect("minecraft:speed", 120));
            details.putInt("CustomPotionColor", COLOR);
            setEffect(details, effect);

            ItemStack stack = load(item);
            MobEffectInstance active = onlyEffect(stack);
            check(PotionUtils.getPotion(stack) == Potions.STRONG_HEALING && PotionUtils.getColor(stack) == COLOR,
                    "Native potion base or color changed");
            check(active.getEffect() == MobEffects.MOVEMENT_SPEED && active.getAmplifier() == 1
                    && active.isAmbient() && !active.isVisible() && active.showIcon()
                    && active.save(new CompoundTag()).getCompound("HiddenEffect").getInt("Duration") == 120,
                    "Custom effect semantics changed in " + form);

            PotionUtils.setPotion(stack, Potions.WATER);
            CompoundTag replacement = effect("minecraft:slowness", 37);
            replacement.putByte("Id", (byte) 2);
            setEffect(stack.getTag(), replacement);
            stack.removeTagKey("CustomPotionColor");
            ItemStack saved = recapture(stack);
            MobEffectInstance updated = onlyEffect(saved);
            check(PotionUtils.getPotion(saved) == Potions.WATER && updated.getEffect() == MobEffects.MOVEMENT_SLOWDOWN
                    && updated.getDuration() == 37 && !updated.isAmbient() && updated.isVisible() && updated.showIcon()
                    && !saved.getTag().contains("CustomPotionColor")
                    && !updated.save(new CompoundTag()).contains("HiddenEffect"), "Old potion properties reappeared");
            saved.removeTagKey(EFFECTS);
            check(PotionUtils.getCustomEffects(recapture(saved)).isEmpty(), "Deleted custom effect reappeared");
        }
    }

    private static void unsupportedMetadata() throws Exception {
        verifyOpaque(potion("minecraft:potion", "minecraft:unknown_fixture_potion"));
        CompoundTag item = potion("minecraft:potion", "minecraft:water");
        setEffect(item.getCompound("tag"), effect("minecraft:unknown_fixture_effect", 53));
        verifyOpaque(item);
        CompoundTag inactive = effect("minecraft:speed", 43);
        inactive.putString("UnrecognizedEffectField", "native effect reader does not keep this");
        setEffect(item.getCompound("tag"), inactive);
        verifyOpaque(item);
        CompoundTag malformed = effect("minecraft:speed", 43);
        malformed.put("HiddenEffect", effect("minecraft:slowness", 93));
        setEffect(item.getCompound("tag"), malformed);
        verifyOpaque(item);
    }

    private static void newerFields() throws Exception {
        CompoundTag item = potion("minecraft:potion", "minecraft:water");
        CompoundTag infinite = effect("minecraft:speed", -1);
        setEffect(item.getCompound("tag"), infinite);
        if (!NEWEST) {
            verifyOpaque(item);
        } else {
            ItemStack restored = load(historicalEnvelope(item));
            check(onlyEffect(restored).getDuration() == -1, "Infinite native duration was not restored");
        }
        CompoundTag withFactor = effect("minecraft:speed", 52);
        CompoundTag factor = new CompoundTag();
        factor.putInt("padding_duration", 16);
        factor.putInt("ticks_active", 8);
        factor.putFloat("factor_current", 0.5F);
        withFactor.put(FACTOR, factor);
        setEffect(item.getCompound("tag"), withFactor);
        if (!NEWEST) {
            verifyOpaque(item);
        } else {
            ItemStack restored = load(historicalEnvelope(item));
            CompoundTag activeFactor = onlyEffect(restored).save(new CompoundTag()).getCompound(FACTOR);
            check(activeFactor.getInt("padding_duration") == 16 && activeFactor.getInt("ticks_active") == 8
                    && activeFactor.getFloat("factor_current") == 0.5F, "Native effect factor did not restore");
        }
    }

    private static CompoundTag potion(String form, String id) {
        CompoundTag item = new CompoundTag();
        item.putString("id", form);
        item.putByte("Count", (byte) 1);
        CompoundTag tag = new CompoundTag();
        tag.putString("Potion", id);
        item.put("tag", tag);
        return item;
    }

    private static CompoundTag effect(String id, int duration) {
        CompoundTag effect = new CompoundTag();
        effect.putString("Id", id);
        effect.putInt("Duration", duration);
        effect.putByte("Amplifier", (byte) 1);
        return effect;
    }

    private static void setEffect(CompoundTag tag, CompoundTag effect) {
        ListTag list = new ListTag();
        list.add(effect);
        tag.put(EFFECTS, list);
    }

    private static ItemStack load(CompoundTag source) throws Exception {
        CompoundTag projected = ItemTransfer.decode(source);
        check(!ItemTransfer.ID.equals(projected.getString("id")), "Potion did not become native: " + source);
        return ItemStack.of(projected);
    }

    private static MobEffectInstance onlyEffect(ItemStack stack) {
        List<MobEffectInstance> effects = PotionUtils.getCustomEffects(stack);
        check(effects.size() == 1, "Expected one native custom effect");
        return effects.get(0);
    }

    private static ItemStack recapture(ItemStack stack) throws Exception {
        return load(ItemTransfer.original(stack.save(new CompoundTag())));
    }

    private static void verifyOpaque(CompoundTag source) throws Exception {
        CompoundTag archived = ItemTransfer.decode(source);
        check(ItemTransfer.ID.equals(archived.getString("id"))
                && source.equals(ItemTransfer.original(archived)), "Unsupported potion did not stay exact: " + source);
    }

    private static CompoundTag historicalEnvelope(CompoundTag source) {
        CompoundTag payload = source.copy();
        payload.remove("Count");
        CompoundTag envelope = new CompoundTag();
        envelope.putString("id", ItemTransfer.ID);
        envelope.putByte("Count", source.getByte("Count"));
        CompoundTag tag = new CompoundTag();
        tag.putInt("NexusItemFormat", 1);
        tag.putString(ItemTransfer.PAYLOAD, payload.toString());
        envelope.put("tag", tag);
        return envelope;
    }
}
