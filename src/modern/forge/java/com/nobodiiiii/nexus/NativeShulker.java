package com.nobodiiiii.nexus;

import com.google.gson.JsonParser;
import com.google.gson.JsonElement;
import com.nobodiiiii.nexus.bridge.ShulkerPayloads;
import java.io.IOException;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/** Project the actual shulker inventory layout for both a tile and its placeable item. */
final class NativeShulker {
    static final String BLOCK_ENTITY_TAG = "BlockEntityTag";

    private NativeShulker() {}

    static CompoundTag captureItem(CompoundTag item) throws Exception {
        CompoundTag portable = item.copy();
        portable.putString("id", ShulkerPayloads.canonicalId(item.getString("id")));
        if (!item.contains("tag")) return portable;
        if (!item.contains("tag", Tag.TAG_COMPOUND)) throw new IOException("Invalid shulker item tag");
        CompoundTag tag = TagParser.parseTag(ShulkerPayloads.captureItem(item.getCompound("tag").toString(), Nexus.VERSION));
        if (tag.contains(BLOCK_ENTITY_TAG)) {
            if (!tag.contains(BLOCK_ENTITY_TAG, Tag.TAG_COMPOUND)) throw new IOException("Invalid shulker BlockEntityTag");
            captureTile(tag.getCompound(BLOCK_ENTITY_TAG));
        }
        portable.put("tag", tag);
        return portable;
    }

    static void captureTile(CompoundTag tag) throws Exception {
        ItemTransfer.normalizeContainerItems(tag, ShulkerPayloads.SLOTS, true);
    }

    static CompoundTag projectItem(CompoundTag item, ItemTransfer.Destination destination) throws Exception {
        if (!item.contains("Count", Tag.TAG_BYTE) || item.getByte("Count") != 1
                || (item.contains("tag") && !item.contains("tag", Tag.TAG_COMPOUND)))
            throw new IOException("Invalid shulker item count or tag");
        ItemStack stack = ItemStack.of(item.copy());
        Block block = Block.byItem(stack.getItem());
        if (!(block instanceof ShulkerBoxBlock shulker) || !ForgeWorldAdapter.itemEnabled(stack, destination.level()))
            throw new IOException("Target is missing the actual shulker box item");
        CompoundTag tag = item.getCompound("tag");
        if (tag.contains("BlockStateTag")) verifyItemState(shulker, tag);
        if (!tag.contains(BLOCK_ENTITY_TAG)) return item;
        CompoundTag data = BlockItem.getBlockEntityData(stack);
        if (data == null || (data.contains("id") && (!data.contains("id", Tag.TAG_STRING)
                || !ShulkerPayloads.ID.equals(data.getString("id")))))
            throw new IOException("Shulker item has incompatible BlockEntityTag");
        if (!(shulker.newBlockEntity(BlockPos.ZERO, shulker.defaultBlockState()) instanceof ShulkerBoxBlockEntity box))
            throw new IOException("Target shulker item has no native tile");
        CompoundTag projected = apply(box, data, destination, true);
        CompoundTag result = item.copy();
        result.getCompound("tag").put(BLOCK_ENTITY_TAG, projected);
        return result;
    }

    private static void verifyItemState(ShulkerBoxBlock block, CompoundTag tag) throws IOException {
        if (!tag.contains("BlockStateTag", Tag.TAG_COMPOUND)) throw new IOException("Invalid shulker BlockStateTag");
        CompoundTag states = tag.getCompound("BlockStateTag");
        for (String key : states.getAllKeys()) {
            Property<?> property = block.getStateDefinition().getProperty(key);
            if (property == null || !states.contains(key, Tag.TAG_STRING) || property.getValue(states.getString(key)).isEmpty())
                throw new IOException("Unsupported shulker item block property " + key);
        }
    }

    static void read(ShulkerBoxBlockEntity box, CompoundTag tag, ItemTransfer.Destination destination) throws Exception {
        apply(box, tag, destination, false);
    }

    private static CompoundTag apply(ShulkerBoxBlockEntity box, CompoundTag payload,
            ItemTransfer.Destination destination, boolean item) throws Exception {
        CompoundTag canonical = payload.copy();
        captureTile(canonical);
        if (canonical.contains("CustomName") && !canonical.contains("CustomName", Tag.TAG_STRING)
                || canonical.contains("Lock") && !canonical.contains("Lock", Tag.TAG_STRING))
            throw new IOException("Invalid shulker name or lock");
        if (canonical.contains("LootTable")) {
            ResourceLocation loot = canonical.contains("LootTable", Tag.TAG_STRING)
                    ? ResourceLocation.tryParse(canonical.getString("LootTable")) : null;
            if (loot == null || (!BuiltInLootTables.EMPTY.equals(loot) && !destination.registeredLoot().test(loot))
                    || !canonical.getList("Items", Tag.TAG_COMPOUND).isEmpty())
                throw new IOException("Unavailable or conflicting shulker loot table");
            canonical.putString("LootTable", loot.toString());
        }
        if (canonical.contains("LootTableSeed") && (!canonical.contains("LootTableSeed", Tag.TAG_LONG)
                || !canonical.contains("LootTable"))) throw new IOException("Invalid shulker loot seed");
        CompoundTag projected = ItemTransfer.decodeContainerItems(canonical, destination);
        for (Tag entry : projected.getList("Items", Tag.TAG_COMPOUND)) {
            CompoundTag slot = (CompoundTag) entry;
            ItemStack stack = ItemStack.of(slot);
            if (stack.isEmpty() || stack.getCount() > stack.getMaxStackSize() || !ForgeWorldAdapter.itemEnabled(stack, destination.level())
                    || !box.canPlaceItemThroughFace(slot.getByte("Slot"), stack, null))
                throw new IOException("Item cannot enter a native shulker slot");
        }

        box.setLootTable(null, 0L);
        box.setCustomName(null);
        CompoundTag nativeTag = projected;
        if (!projected.contains("ForgeData") && box.saveWithoutMetadata().contains("ForgeData")) {
            nativeTag = projected.copy();
            nativeTag.put("ForgeData", new CompoundTag());
        }
        box.load(nativeTag);
        CompoundTag saved = item ? box.saveWithoutMetadata() : box.saveWithFullMetadata();
        captureTile(saved);
        if (item) canonical.remove("id");
        if (canonical.contains("Items") && canonical.getList("Items", Tag.TAG_COMPOUND).isEmpty()) canonical.remove("Items");
        if (canonical.getString("Lock").isEmpty()) canonical.remove("Lock");
        if (canonical.getLong("LootTableSeed") == 0) canonical.remove("LootTableSeed");
        verifyName(canonical, saved);
        if (!Objects.equals(canonical.get("Items"), saved.get("Items"))
                || !Objects.equals(canonical.get("LootTable"), saved.get("LootTable"))
                || !Objects.equals(canonical.get("LootTableSeed"), saved.get("LootTableSeed"))
                || !Objects.equals(canonical.get("Lock"), saved.get("Lock"))
                || !Nexus.preservesNbt(canonical, saved))
            throw new IOException("Native shulker did not retain its inventory or payload");
        return projected;
    }

    private static void verifyName(CompoundTag expected, CompoundTag actual) throws IOException {
        if (expected.contains("CustomName") != actual.contains("CustomName"))
            throw new IOException("Native shulker did not retain its custom name");
        if (expected.contains("CustomName")) {
            JsonElement wanted = JsonParser.parseString(expected.getString("CustomName"));
            JsonElement observed = JsonParser.parseString(actual.getString("CustomName"));
            boolean literal = wanted.isJsonPrimitive() && wanted.getAsJsonPrimitive().isString()
                    && observed.isJsonObject() && observed.getAsJsonObject().size() == 1
                    && wanted.equals(observed.getAsJsonObject().get("text"));
            if (!wanted.equals(observed) && !literal)
                throw new IOException("Native shulker changed its name component");
            expected.remove("CustomName");
        }
    }
}
