package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.bridge.PortableItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

final class NativeItemViews implements NativeItemFixture.Adapter<ItemStack> {
    private NativeItemViews() {}

    static void exchange(ItemStack extra) throws Exception {
        var sword=new ItemStack(Items.DIAMOND_SWORD);
        sword.setDamageValue(23);
        NativeItemFixture.exchange(Nexus.VERSION,new NativeItemViews(),
            new ItemStack(Items.RED_WOOL,4),new ItemStack(Items.EGG,7),sword,extra);
    }

    public Resource capture(ItemStack stack) {
        return stack.isEmpty() ? null : Resource.item(ModernItems.unit(stack),stack.getCount());
    }
    public ItemStack machine(Resource resource) { return ModernItems.materialize(resource.item(),resource.amount()); }
    public ItemStack inventory(PortableItem input) throws Exception {
        var entry=ItemTransfer.decode(ModernItems.tag(input.encoded()));
        if (entry.getByte("Slot")!=7) throw new AssertionError("Item slot lost");
        return ModernPlatform.parse(entry);
    }
    public boolean sealed(ItemStack stack) { return stack.is(Nexus.UNAVAILABLE_ITEM.get()); }
}
