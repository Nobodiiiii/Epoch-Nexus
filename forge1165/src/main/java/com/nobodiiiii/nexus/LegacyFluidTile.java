package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import net.minecraft.fluid.Fluid;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.registries.ForgeRegistries;
import java.io.IOException;

abstract class LegacyFluidTile extends TileEntity {
    LegacyFluidTile() { super(LegacyContent.type); }
    static int amount(FluidStack stack) { return stack.getAmount(); }
    static Resource resource(FluidStack stack, int amount) {
        if (stack == null || stack.isEmpty() || amount < 1) return null;
        ResourceLocation key = stack.getFluid().getRegistryName();
        if (key == null) return null;
        try { return new Resource(Kind.FLUID, key.toString(), amount, stack.hasTag() ? LegacyItems.fields(stack.getTag()).toString() : ""); }
        catch (IOException | IllegalArgumentException invalid) { return null; }
    }
    static FluidStack fluid(Resource resource) {
        if (resource == null || resource.kind() != Kind.FLUID || resource.amount() > Integer.MAX_VALUE) return null;
        try {
            Fluid fluid = ForgeRegistries.FLUIDS.getValue(new ResourceLocation(resource.id()));
            if (fluid == null) return null;
            FluidStack stack = new FluidStack(fluid,(int)resource.amount());
            if (!resource.nbt().isEmpty()) stack.setTag(LegacyItems.nativeTag(SnbtFields.parse(resource.nbt())));
            return resource.equals(resource(stack,stack.getAmount())) ? stack : null;
        } catch (IOException | IllegalArgumentException invalid) { return null; }
    }
}
