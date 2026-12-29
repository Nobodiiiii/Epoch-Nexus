package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.fluids.*;
import java.io.IOException;

abstract class LegacyFluidTile extends TileEntity {
    static int amount(FluidStack stack) { return stack.amount; }
    static Resource resource(FluidStack stack, int amount) {
        if (stack == null || stack.getFluid() == null || amount < 1) return null;
        String name = FluidRegistry.getDefaultFluidName(stack.getFluid());
        if (name == null) name = stack.getFluid().getName();
        if (name.indexOf(':') < 0) name = "minecraft:" + name;
        try { return new Resource(Kind.FLUID, name, amount, stack.tag == null ? "" : LegacyItems.fields(stack.tag).toString()); }
        catch (IOException | IllegalArgumentException invalid) { return null; }
    }
    static FluidStack fluid(Resource resource) {
        if (resource == null || resource.kind() != Kind.FLUID) return null;
        Fluid fluid = FluidRegistry.getFluid(resource.id());
        if (fluid == null) fluid = FluidRegistry.getFluid(resource.id().substring(resource.id().indexOf(':') + 1));
        if (fluid == null) return null;
        FluidStack stack = new FluidStack(fluid, (int)resource.amount());
        try {
            if (!resource.nbt().isEmpty()) stack.tag = LegacyItems.nativeTag(SnbtFields.parse(resource.nbt()));
            Resource actual = resource(stack, stack.amount);
            return actual != null && actual.id().equals(resource.id()) ? stack : null;
        } catch (IOException invalid) { return null; }
    }
}
