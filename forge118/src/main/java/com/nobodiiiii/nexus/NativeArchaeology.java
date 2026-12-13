package com.nobodiiiii.nexus;

import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;

/** 1.18.2 keeps archaeology blocks and items in the existing unavailable representations. */
final class NativeArchaeology {
    private NativeArchaeology() {}

    static void capture(BlockEntity entity, CompoundTag tag) {}

    static void verifyMissingPayload(BlockEntity entity) {}

    static void read(BlockEntity entity, CompoundTag tag, ItemTransfer.Destination destination) throws IOException {
        throw new IOException("Archaeology block entity is unavailable in 1.18.2");
    }

    static CompoundTag projectItem(CompoundTag stack, ItemTransfer.Destination destination) throws IOException {
        throw new IOException("Archaeology block item is unavailable in 1.18.2");
    }
}
