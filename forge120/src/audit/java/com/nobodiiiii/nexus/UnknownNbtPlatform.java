package com.nobodiiiii.nexus;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.ForgeRegistry;

final class UnknownNbtPlatform {
    static void registerUnavailableItem() throws ReflectiveOperationException {
        ((MappedRegistry<?>) BuiltInRegistries.ITEM).unfreeze();
        var items = (ForgeRegistry<Item>) ForgeRegistries.ITEMS;
        items.unfreeze();
        Item item = new Item(new Item.Properties());
        items.register(-1, Nexus.UNAVAILABLE_ITEM.getId(), item);
        UnknownNbtTest.bind(Nexus.UNAVAILABLE_ITEM, item);
    }

    static Nexus.UnknownBlock registerUnknown() throws ReflectiveOperationException {
        ((MappedRegistry<?>) BuiltInRegistries.BLOCK).unfreeze();
        var blocks = (ForgeRegistry<net.minecraft.world.level.block.Block>) ForgeRegistries.BLOCKS;
        blocks.unfreeze();
        Nexus.UnknownBlock block = new Nexus.UnknownBlock();
        blocks.register(-1, Nexus.UNKNOWN.getId(), block);
        UnknownNbtTest.bind(Nexus.UNKNOWN, block);

        ((MappedRegistry<?>) BuiltInRegistries.BLOCK_ENTITY_TYPE).unfreeze();
        var types = (ForgeRegistry<BlockEntityType<?>>) ForgeRegistries.BLOCK_ENTITY_TYPES;
        types.unfreeze();
        BlockEntityType<Nexus.UnknownEntity> type = BlockEntityType.Builder.of(Nexus.UnknownEntity::new, block).build(null);
        types.register(-1, Nexus.UNKNOWN_ENTITY.getId(), type);
        UnknownNbtTest.bind(Nexus.UNKNOWN_ENTITY, type);

        ((MappedRegistry<?>) BuiltInRegistries.ITEM).unfreeze();
        var items = (ForgeRegistry<net.minecraft.world.item.Item>) ForgeRegistries.ITEMS;
        items.unfreeze();
        AppearanceClient.UnknownItem item = new AppearanceClient.UnknownItem();
        items.register(-1, Nexus.UNKNOWN_ITEM.getId(), item);
        UnknownNbtTest.bind(Nexus.UNKNOWN_ITEM, item);
        return block;
    }
}
