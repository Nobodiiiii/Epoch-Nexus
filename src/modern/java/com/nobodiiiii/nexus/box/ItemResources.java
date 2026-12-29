package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernItems;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.world.item.ItemStack;

/** Adapter for both loaders. The item layer alone handles registry and envelope details. */
final class ItemResources {
    private ItemResources() {}

    static Resource capture(ItemStack stack) {
        return Resource.item(ModernItems.unit(stack),stack.getCount());
    }

    static ItemStack stack(Resource resource) {
        return resource==null ? ItemStack.EMPTY : ModernItems.materialize(resource.item(),resource.amount());
    }

    static ItemStack unit(Resource resource) { return ModernItems.materialize(resource.item(),1); }
}
