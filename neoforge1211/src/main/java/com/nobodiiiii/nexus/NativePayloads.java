package com.nobodiiiii.nexus;

import java.io.IOException;
import java.util.function.Predicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/** Keep component-era block entities in their native world. A foreign page can only
 * carry a sealed placeholder, never an executable copy of another instance's tile. */
abstract class NativePayloads {
    static CompoundTag capturePayload(BlockEntity entity) {
        var tag = ModernPlatform.full(entity);
        tag.putString("NexusNativeVersion", Nexus.VERSION);
        return tag;
    }

    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        throw new IOException("Missing native block entity payload");
    }

    static void readPayload(BlockEntity entity, CompoundTag tag, Predicate<ResourceLocation> registeredLoot,
                            RecipeManager recipes, Level level) throws IOException {
        if (!Nexus.VERSION.equals(tag.getString("NexusNativeVersion")))
            throw new IOException("Foreign block entity is not a native component payload");
        var nativeTag = tag.copy();
        nativeTag.remove("NexusNativeVersion");
        entity.loadWithComponents(nativeTag, level.registryAccess());
        if (!Nexus.preservesNbt(nativeTag, entity.saveWithFullMetadata(level.registryAccess())))
            throw new IOException("Native block entity lost data");
    }
}
