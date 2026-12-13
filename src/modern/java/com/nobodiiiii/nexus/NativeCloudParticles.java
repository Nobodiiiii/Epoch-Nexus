package com.nobodiiiii.nexus;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.nobodiiiii.nexus.bridge.ActorNbt;
import java.io.IOException;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ItemParticleOption;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

/** Allows the native block-option serializer to expand defaults after the option is verified. */
final class NativeCloudParticles {
    interface Parser {
        ParticleOptions parse(StringReader command) throws CommandSyntaxException;
    }

    static void captureItemOption(Entity entity, CompoundTag saved) {
        if (!(entity instanceof AreaEffectCloud cloud) || !(cloud.getParticle() instanceof ItemParticleOption item)
                || item.getType() != ParticleTypes.ITEM) return;
        ItemStack stack = item.getItem();
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        if (stack.isEmpty() || id == null) return;
        CompoundTag nbt = stack.getTag();
        // 1.18 ItemInput.serialize creates a buffer with the numeric ID as capacity.
        saved.putString("Particle", "minecraft:item " + id + (nbt == null ? "" : nbt.toString()));
    }

    static void verifyItemOption(ActorNbt view, Entity entity, CompoundTag expected, CompoundTag observed,
            Parser parser) throws Exception {
        if (!(entity instanceof AreaEffectCloud cloud) || !(cloud.getParticle() instanceof ItemParticleOption actual)
                || actual.getType() != ParticleTypes.ITEM || !expected.contains("Particle", Tag.TAG_STRING)
                || !observed.contains("Particle", Tag.TAG_STRING)) return;
        if (actual.getItem().isEmpty()) throw new IOException("Native cloud particle has no item identity");
        String encoded = expected.getString("Particle");
        String command = observed.getString("Particle");
        if (encoded.equals(command)) return;
        StringReader reader = new StringReader(encoded);
        if (parser.parse(reader) instanceof ItemParticleOption wanted && !reader.canRead()
                && wanted.getType() == actual.getType()
                && wanted.getItem().save(new CompoundTag()).equals(actual.getItem().save(new CompoundTag()))) {
            view.confirmCloudParticle(encoded, command);
            expected.putString("Particle", command);
        }
    }

    static void verifyBlockOption(ActorNbt view, Entity entity, CompoundTag expected, CompoundTag observed,
            Parser parser) throws Exception {
        if (!(entity instanceof AreaEffectCloud cloud) || !(cloud.getParticle() instanceof BlockParticleOption actual)
                || !expected.contains("Particle", Tag.TAG_STRING) || !observed.contains("Particle", Tag.TAG_STRING)) {
            return;
        }
        String encoded = expected.getString("Particle");
        String nativeCommand = observed.getString("Particle");
        if (encoded.equals(nativeCommand)) return;
        StringReader reader = new StringReader(encoded);
        if (parser.parse(reader) instanceof BlockParticleOption wanted && !reader.canRead()
                && wanted.getType() == actual.getType() && wanted.getState() == actual.getState()) {
            view.confirmCloudParticle(encoded, nativeCommand);
            expected.putString("Particle", nativeCommand);
        }
    }
}
