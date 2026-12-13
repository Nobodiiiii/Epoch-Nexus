package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.Direction;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.registries.ForgeRegistries;

final class BoxCapabilities {
    private BoxCapabilities() {}

    static <T> T find(BlockEntity tile, Capability<T> capability, Direction face) {
        var handler = tile.getCapability(capability, face).orElse(null);
        if (handler != null || face != null) return handler;
        for (var candidate : Direction.values()) {
            handler = tile.getCapability(capability, candidate).orElse(null);
            if (handler != null) return handler;
        }
        return null;
    }

    static Resource resource(ItemStack stack, int amount) {
        var data = stack.save(new CompoundTag());
        data.remove("id");
        data.remove("Count");
        return new Resource(Kind.ITEM, ForgeRegistries.ITEMS.getKey(stack.getItem()).toString(), amount,
            data.isEmpty() ? "" : data.toString());
    }

    static ItemStack item(String id, String nbt, long amount) {
        if (amount == 0) return ItemStack.EMPTY;
        var key = ResourceLocation.tryParse(id);
        if (key == null || !ForgeRegistries.ITEMS.containsKey(key)) return ItemStack.EMPTY;
        var data = tag(nbt);
        data.putString("id", id);
        data.putByte("Count", (byte) 1);
        var stack = ItemStack.of(data);
        stack.setCount((int) amount);
        return stack;
    }

    static Resource resource(FluidStack stack, int amount) {
        return new Resource(Kind.FLUID, ForgeRegistries.FLUIDS.getKey(stack.getFluid()).toString(), amount,
            stack.getTag() == null ? "" : stack.getTag().toString());
    }

    static FluidStack fluid(String id, String nbt, long amount) {
        if (amount == 0) return FluidStack.EMPTY;
        var key = ResourceLocation.tryParse(id);
        if (key == null || !ForgeRegistries.FLUIDS.containsKey(key)) return FluidStack.EMPTY;
        var stack = new FluidStack(ForgeRegistries.FLUIDS.getValue(key), (int) amount);
        if (!nbt.isEmpty()) stack.setTag(tag(nbt));
        return stack;
    }

    private static CompoundTag tag(String snbt) {
        try {
            return snbt.isEmpty() ? new CompoundTag() : TagParser.parseTag(snbt);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException invalid) {
            throw new IllegalArgumentException("无效代理资源 NBT", invalid);
        }
    }
}
