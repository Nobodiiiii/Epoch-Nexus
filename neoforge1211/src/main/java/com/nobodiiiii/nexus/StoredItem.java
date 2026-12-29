package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;

final class StoredItem extends Item {
    StoredItem() { super(new Properties()); }

    @Override public Component getName(ItemStack stack) {
        if (!Features.NAMES) return super.getName(stack);
        var tag = ModernPlatform.data(stack);
        String label = tag == null ? "" : ItemTransfer.ICONS.label(tag.getString(ItemIconStore.TAG), tag.getString("NexusOriginalId"));
        return label.isEmpty() ? super.getName(stack) : ForgeBindings.text(label);
    }

    static IClientItemExtensions extensions() {
        return new IClientItemExtensions() {
            @Override public BlockEntityWithoutLevelRenderer getCustomRenderer() { return Renderer.INSTANCE; }
        };
    }

    private static final class Renderer extends BlockEntityWithoutLevelRenderer {
        static final Renderer INSTANCE = new Renderer();
        Renderer() { super(Minecraft.getInstance().getBlockEntityRenderDispatcher(), Minecraft.getInstance().getEntityModels()); }
        @Override public void renderByItem(ItemStack stack, net.minecraft.world.item.ItemDisplayContext context,
                                           PoseStack pose, MultiBufferSource buffers, int light, int overlay) {
            ModernItemIcons.draw(stack, context.name(), pose, buffers, light, overlay);
        }
    }

    static void renderIcon(Minecraft mc, ItemStack stack) {
        ItemIconGui.render(mc, stack);
    }
}
