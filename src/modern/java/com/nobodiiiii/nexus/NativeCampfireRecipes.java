package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.CampfirePayloads;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CampfireCookingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;

/** Verifies a loaded campfire recipe without asking a custom recipe to run against a world. */
final class NativeCampfireRecipes {
    private static final Field INGREDIENT_VALUES = ingredientValues();

    private NativeCampfireRecipes() {}

    static void capture(CampfireBlockEntity campfire, CompoundTag canonical, RecipeManager recipes, Level level) throws Exception {
        ListTag witnesses = witnesses(campfire.getItems(), canonical, recipes, level);
        if (!witnesses.isEmpty()) canonical.put(CampfirePayloads.RECIPES, witnesses);
    }

    static void read(CampfireBlockEntity campfire, CompoundTag canonical, RecipeManager recipes, Level level) throws Exception {
        if (!canonical.contains("Items", Tag.TAG_LIST)) throw new IOException("Missing campfire item list");
        CompoundTag expected = canonical.copy();
        ItemTransfer.normalizeContainerItems(expected, CampfirePayloads.SLOTS);
        Tag supplied = expected.get(CampfirePayloads.RECIPES);
        String source = expected.getString(CampfirePayloads.SOURCE);
        expected.remove(CampfirePayloads.RECIPES);
        expected.remove(CampfirePayloads.SOURCE);
        CompoundTag projected = ItemTransfer.decodeContainerItems(expected);
        for (Tag entry : projected.getList("Items", Tag.TAG_COMPOUND)) {
            if (ItemTransfer.ID.equals(((CompoundTag) entry).getString("id")))
                throw new IOException("A campfire has an unavailable operating item");
        }
        NonNullList<ItemStack> items = NonNullList.withSize(CampfirePayloads.SLOTS, ItemStack.EMPTY);
        ContainerHelper.loadAllItems(projected, items);
        ListTag actual = witnesses(items, projected, recipes, level);
        if (supplied != null) {
            if (!sameWitnesses(supplied, actual)) throw new IOException("Campfire recipe no longer matches its recorded output");
        } else if (!actual.isEmpty() && !Nexus.VERSION.equals(source)) {
            throw new IOException("An occupied campfire has no source recipe witness");
        }
        campfire.load(projected);
        CompoundTag saved = campfire.saveWithFullMetadata();
        ItemTransfer.normalizeContainerItems(saved, CampfirePayloads.SLOTS);
        if (!Nexus.preservesNbt(expected, saved)) throw new IOException("Campfire native readback changed its items or timers");
    }

    private static int[] timers(CompoundTag payload, String field) throws IOException {
        if (!payload.contains(field, Tag.TAG_INT_ARRAY)) throw new IOException("Missing native campfire timers");
        int[] data = payload.getIntArray(field);
        if (data.length != CampfirePayloads.SLOTS) throw new IOException("Invalid native campfire timer count");
        return data;
    }

    private static ListTag witnesses(List<ItemStack> items, CompoundTag payload, RecipeManager recipes, Level level)
            throws Exception {
        int[] progress = timers(payload, "CookingTimes"), total = timers(payload, "CookingTotalTimes");
        ListTag witnesses = new ListTag();
        int occupied = 0;
        for (int slot = 0; slot < items.size(); slot++) if (!items.get(slot).isEmpty()) occupied |= 1 << slot;
        CampfirePayloads.verifyTimers(progress, total, occupied);
        List<CampfireCookingRecipe> options = null;
        for (int slot = 0; slot < items.size(); slot++) {
            ItemStack item = items.get(slot);
            if (item.isEmpty()) continue;
            if (item.getCount() != 1 || item.getItem() == Nexus.UNAVAILABLE_ITEM.get())
                throw new IOException("Campfire input cannot operate in slot " + slot);
            if (options == null) options = eligibleRecipes(recipes);
            CampfireCookingRecipe match = null;
            for (CampfireCookingRecipe option : options) {
                if (!option.getIngredients().get(0).test(item)) continue;
                if (match != null) throw new IOException("Campfire input has multiple eligible recipes");
                match = option;
            }
            if (match == null || match.getCookingTime() <= 0) throw new IOException("Campfire input has no eligible recipe");
            ItemStack result = NativeStates.campfireResult(match, level);
            if (result.isEmpty() || result.getItem() == Nexus.UNAVAILABLE_ITEM.get())
                throw new IOException("Campfire recipe result cannot operate");
            CompoundTag witness = new CompoundTag();
            witness.putByte("Slot", (byte) slot);
            witness.putString("Recipe", match.getId().toString());
            witness.putInt("Duration", match.getCookingTime());
            witness.put("Result", ItemTransfer.original(result.save(new CompoundTag())));
            witnesses.add(witness);
        }
        return witnesses;
    }

    private static List<CampfireCookingRecipe> eligibleRecipes(RecipeManager recipes) throws IOException {
        if (recipes == null) throw new IOException("Native campfire recipe registry is unavailable");
        List<CampfireCookingRecipe> eligible = new ArrayList<>();
        for (Recipe<?> recipe : recipes.getAllRecipesFor(RecipeType.CAMPFIRE_COOKING)) {
            if (recipe.getClass() != CampfireCookingRecipe.class)
                throw new IOException("Custom campfire recipe prevents exact ingredient verification");
            CampfireCookingRecipe campfire = (CampfireCookingRecipe) recipe;
            if (campfire.getIngredients().size() != 1 || !vanillaIngredient(campfire.getIngredients().get(0)))
                throw new IOException("Custom campfire ingredient prevents exact ingredient verification");
            eligible.add(campfire);
        }
        return eligible;
    }

    private static Field ingredientValues() {
        for (String name : new String[]{"values", "f_43902_"}) try {
            Field field = Ingredient.class.getDeclaredField(name);
            if (field.getType() == Ingredient.Value[].class && field.trySetAccessible()) return field;
        } catch (NoSuchFieldException | SecurityException inaccessible) {
            // Without access, an Ingredient can hide arbitrary Forge Value implementations.
        }
        return null;
    }

    private static boolean vanillaIngredient(Ingredient ingredient) throws IOException {
        if (ingredient.getClass() != Ingredient.class || INGREDIENT_VALUES == null) return false;
        try {
            if (!(INGREDIENT_VALUES.get(ingredient) instanceof Ingredient.Value[] values)) return false;
            for (Ingredient.Value value : values) {
                if (value == null || (value.getClass() != Ingredient.ItemValue.class && value.getClass() != Ingredient.TagValue.class))
                    return false;
            }
            return true;
        } catch (IllegalAccessException inaccessible) {
            throw new IOException("Cannot verify native campfire ingredient values", inaccessible);
        }
    }

    private static boolean sameWitnesses(Tag expected, ListTag actual) {
        if (!(expected instanceof ListTag supplied) || supplied.size() != actual.size()) return false;
        CompoundTag[] bySlot = new CompoundTag[CampfirePayloads.SLOTS];
        for (Tag element : supplied) {
            if (!(element instanceof CompoundTag witness) || !witness.contains("Slot", Tag.TAG_BYTE)) return false;
            int slot = witness.getByte("Slot");
            if (slot < 0 || slot >= bySlot.length || bySlot[slot] != null) return false;
            bySlot[slot] = witness;
        }
        for (Tag element : actual) {
            CompoundTag witness = (CompoundTag) element;
            if (!witness.equals(bySlot[witness.getByte("Slot")])) return false;
        }
        return true;
    }
}
