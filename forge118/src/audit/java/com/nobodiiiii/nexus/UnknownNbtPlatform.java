package com.nobodiiiii.nexus;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.ForgeRegistry;

final class UnknownNbtPlatform {
    static void registerUnavailableItem() throws ReflectiveOperationException {
        ((MappedRegistry<?>) Registry.ITEM).unfreeze();
        var items = (ForgeRegistry<Item>) ForgeRegistries.ITEMS;
        items.unfreeze();
        Item item = new Item(new Item.Properties());
        items.register(item.setRegistryName(Nexus.UNAVAILABLE_ITEM.getId()));
        UnknownNbtTest.bind(Nexus.UNAVAILABLE_ITEM, item);
    }

    static Nexus.UnknownBlock registerUnknown() throws ReflectiveOperationException {
        ((MappedRegistry<?>) Registry.BLOCK).unfreeze();
        var blocks = (ForgeRegistry<Block>) ForgeRegistries.BLOCKS;
        blocks.unfreeze();
        Nexus.UnknownBlock block = new Nexus.UnknownBlock();
        blocks.register(block.setRegistryName(Nexus.UNKNOWN.getId()));
        UnknownNbtTest.bind(Nexus.UNKNOWN, block);

        ((MappedRegistry<?>) Registry.BLOCK_ENTITY_TYPE).unfreeze();
        var types = (ForgeRegistry<BlockEntityType<?>>) ForgeRegistries.BLOCK_ENTITIES;
        types.unfreeze();
        BlockEntityType<Nexus.UnknownEntity> type = BlockEntityType.Builder.of(Nexus.UnknownEntity::new, block).build(null);
        types.register(type.setRegistryName(Nexus.UNKNOWN_ENTITY.getId()));
        UnknownNbtTest.bind(Nexus.UNKNOWN_ENTITY, type);

        ((MappedRegistry<?>) Registry.ITEM).unfreeze();
        var items = (ForgeRegistry<Item>) ForgeRegistries.ITEMS;
        items.unfreeze();
        Item item = new BlockItem(block, new Item.Properties().tab(CreativeModeTab.TAB_TOOLS));
        items.register(item.setRegistryName(Nexus.UNKNOWN_ITEM.getId()));
        UnknownNbtTest.bind(Nexus.UNKNOWN_ITEM, item);
        return block;
    }
}
