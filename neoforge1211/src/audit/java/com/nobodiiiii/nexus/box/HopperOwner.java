package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.BlockBoxProxyBridgeTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.neoforge.items.ItemStackHandler;
import java.util.List;

/** Generate the real 1.21.1 component payload before exchanging it with a pre-component hopper. */
public final class HopperOwner extends ItemStackHandler implements HopperViewAudit.Storage {
    private HopperOwner() { super(9); }
    @Override public boolean isItemValid(int slot,ItemStack stack) { return slot==0; }

    private static HopperViewAudit.Sample sample(ItemStack stack,boolean foreign) {
        var identity=ItemResources.capture(stack).item().identity();
        return new HopperViewAudit.Sample(identity.id(),identity.data(),stack.getMaxStackSize(),foreign);
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("nexus.instanceId","hopper-owner");
        try {
            BlockBoxProxyBridgeTest.bootstrapHopper();
            var part=new ItemStack(Items.WIND_CHARGE);
            part.set(DataComponents.CUSTOM_DATA,CustomData.of(TagParser.parseTag("{grade:4b,private:[I;1,9]}")));
            part.set(DataComponents.MAX_STACK_SIZE,16);
            var tool=new ItemStack(Items.MACE);
            tool.setDamageValue(42);
            HopperViewAudit.peer(Integer.parseInt(args[0]),new HopperOwner(),List.of(
                sample(new ItemStack(Items.IRON_INGOT),false),sample(new ItemStack(Items.BREEZE_ROD),true),
                sample(new ItemStack(Items.TRIAL_KEY),true),sample(part,true),sample(tool,true)));
        } finally { net.minecraft.Util.shutdownExecutors(); }
    }
}
