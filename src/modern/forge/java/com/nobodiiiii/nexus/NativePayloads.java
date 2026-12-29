package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

abstract class NativePayloads {
    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        NativeBookDisplays.verifyMissingPayload(entity);
        NativeJukeboxRecord.verifyMissingPayload(entity);
        NativeArchaeology.verifyMissingPayload(entity);
    }

    static CompoundTag capturePayload(BlockEntity entity) {
        Level level = entity.getLevel();
        return capturePayload(entity, entity.getClass() == CampfireBlockEntity.class && level != null ? level.getRecipeManager() : null);
    }

    static CompoundTag capturePayload(BlockEntity entity, RecipeManager recipes) {
        CompoundTag tag = entity.saveWithFullMetadata();
        if (EndGatewayPayloads.ID.equals(tag.getString("id"))) {
            NativeEndGateway.capture(entity, tag);
            return tag;
        }
        if (entity.getClass() == ConduitBlockEntity.class) {
            NativeConduit.capture((ConduitBlockEntity) entity, tag);
            return tag;
        }
        if (entity.getClass() == BeaconBlockEntity.class) {
            try {
                NativeBeacon.capture(tag);
            } catch (IOException unverified) {
                tag.putBoolean(BeaconPayloads.UNVERIFIED, true);
            }
            return tag;
        }
        if (entity.getClass() == ShulkerBoxBlockEntity.class) {
            try {
                NativeShulker.captureTile(tag);
            } catch (Exception malformed) {
                // Keep a malformed or disallowed inventory in the original whole tile.
            }
            return tag;
        }
        if (ArchaeologyPayloads.isTile(tag.getString("id"))) {
            NativeArchaeology.capture(entity, tag);
            return tag;
        }
        int slots = BlockPayloads.containerSlots(tag.getString("id"));
        try {
            if(slots==0 && tag.contains("Items"))slots=BlockPayloads.genericContainerSlots(tag.toString());
            if (entity.getClass() == LecternBlockEntity.class) NativeBookDisplays.capture((LecternBlockEntity) entity, tag);
            if (entity.getClass() == JukeboxBlockEntity.class) NativeJukeboxRecord.capture(tag);
            if (slots > 0) {
                ItemTransfer.normalizeContainerItems(tag, slots);
                if (entity.getClass() == CampfireBlockEntity.class)
                    NativeCampfireRecipes.capture((CampfireBlockEntity) entity, tag, recipes, entity.getLevel());
            }
        } catch (Exception malformed) {
            // Keep the raw payload so a target can preserve the entire incompatible tile.
        }
        return tag;
    }

    static void readPayload(BlockEntity entity, CompoundTag tag, Predicate<ResourceLocation> registeredLoot, RecipeManager recipes)
            throws Exception {
        readPayload(entity, tag, registeredLoot, recipes, null);
    }

    static void readPayload(BlockEntity entity, CompoundTag tag, Predicate<ResourceLocation> registeredLoot, RecipeManager recipes,
            Level level) throws Exception {
        String id = tag.getString("id");
        if (!ForgeWorldAdapter.blockEntityId(entity).equals(id))
            throw new IOException("Incompatible entity type");
        if (EndGatewayPayloads.ID.equals(id)) {
            NativeEndGateway.read(entity, tag);
            return;
        }
        ItemTransfer.Destination items = new ItemTransfer.Destination(level, registeredLoot);
        if (ArchaeologyPayloads.isTile(id)) {
            NativeArchaeology.read(entity, tag, items);
            return;
        }
        if (ShulkerPayloads.ID.equals(id)) {
            if (entity.getClass() != ShulkerBoxBlockEntity.class) throw new IOException("Unsupported native shulker implementation");
            NativeShulker.read((ShulkerBoxBlockEntity) entity, tag, items);
            return;
        }
        if (ConduitPayloads.ID.equals(id)) {
            if (entity.getClass() != ConduitBlockEntity.class) throw new IOException("Unsupported native conduit implementation");
            NativeConduit.read((ConduitBlockEntity) entity, tag);
            return;
        }
        if (BeaconPayloads.ID.equals(id)) {
            if (entity.getClass() != BeaconBlockEntity.class) throw new IOException("Unsupported native beacon implementation");
            NativeBeacon.read((BeaconBlockEntity) entity, tag);
            return;
        }
        if (NativeBookDisplays.LECTERN.equals(id)) {
            if (entity.getClass() != LecternBlockEntity.class) throw new IOException("Unsupported native lectern implementation");
            NativeBookDisplays.read((LecternBlockEntity) entity, tag, level);
            return;
        }
        if (JukeboxPayloads.ID.equals(id)) {
            if (entity.getClass() != JukeboxBlockEntity.class) throw new IOException("Unsupported native jukebox implementation");
            NativeJukeboxRecord.read((JukeboxBlockEntity) entity, tag, level);
            return;
        }
        if (CampfirePayloads.ID.equals(id)) {
            if (entity.getClass() != CampfireBlockEntity.class) throw new IOException("Unsupported native campfire implementation");
            NativeCampfireRecipes.read((CampfireBlockEntity) entity, tag, recipes, level);
            return;
        }
        int slots = BlockPayloads.containerSlots(id);
        boolean generic=slots==0 && tag.contains("Items");
        if(generic)slots=BlockPayloads.genericContainerSlots(tag.toString());
        RecipeType<?> furnaceType = furnaceRecipeType(id);
        CompoundTag nativeTag;
        if (slots > 0) {
            if (tag.contains("LootTable")) {
                ResourceLocation loot = tag.contains("LootTable", Tag.TAG_STRING)
                        ? ResourceLocation.tryParse(tag.getString("LootTable")) : null;
                // Opening a native container consumes even an unresolved loot-table reference.
                if (loot == null || (!BuiltInLootTables.EMPTY.equals(loot) && !registeredLoot.test(loot)))
                    throw new IOException("Unavailable container loot table");
            }
            if (furnaceType != null) verifyRecipeLedger(tag, recipes, furnaceType);
            ItemTransfer.normalizeContainerItems(tag, slots);
            boolean active = furnaceType != null && (tag.getInt("BurnTime") > 0 || tag.getInt("CookTime") > 0)
                    || "minecraft:brewing_stand".equals(id) && tag.getInt("BrewTime") > 0;
            nativeTag = ItemTransfer.decodeContainerItems(tag, items, active);
        } else nativeTag = tag.copy();
        if (NativeBookDisplays.BOOKSHELF.equals(id)) NativeBookshelves.read(entity, nativeTag, level);
        else entity.load(nativeTag);
        CompoundTag saved = entity.saveWithFullMetadata();
        if (generic && BlockPayloads.genericContainerSlots(saved.toString())!=slots)
            throw new IOException("The native container dropped its Items list");
        if (slots > 0) ItemTransfer.normalizeContainerItems(saved, slots);
        if (furnaceType != null && !tag.getCompound("RecipesUsed").equals(saved.getCompound("RecipesUsed")))
            throw new IOException("Cooking experience ledger changed during load");
        if (!Nexus.preservesNbt(tag, saved)) throw new IOException("Entity payload would lose data");
    }

    private static RecipeType<?> furnaceRecipeType(String id) {
        return switch (id) {
            case "minecraft:furnace" -> RecipeType.SMELTING;
            case "minecraft:blast_furnace" -> RecipeType.BLASTING;
            case "minecraft:smoker" -> RecipeType.SMOKING;
            default -> null;
        };
    }

    private static void verifyRecipeLedger(CompoundTag payload, RecipeManager recipes, RecipeType<?> expected) throws IOException {
        if (!payload.contains("RecipesUsed")) return;
        if (!payload.contains("RecipesUsed", Tag.TAG_COMPOUND)) throw new IOException("Invalid cooking experience ledger");
        CompoundTag ledger = payload.getCompound("RecipesUsed");
        for (String name : ledger.getAllKeys()) {
            ResourceLocation recipeId = ResourceLocation.tryParse(name);
            // Native experience claiming skips missing recipes and clears the entire ledger.
            if (!ledger.contains(name, Tag.TAG_INT) || ledger.getInt(name) <= 0 || recipeId == null || recipes == null
                    || recipes.byKey(recipeId).filter(recipe -> recipe instanceof AbstractCookingRecipe && recipe.getType() == expected).isEmpty())
                throw new IOException("Unavailable cooking experience recipe " + name);
        }
    }

}
