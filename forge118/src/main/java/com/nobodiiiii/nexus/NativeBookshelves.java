package com.nobodiiiii.nexus;

import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

final class NativeBookshelves {
    private NativeBookshelves() {}

    static boolean hasBooks(BlockState state) { return false; }

    static void read(BlockEntity entity, CompoundTag nativePayload, Level level) throws IOException {
        throw new IOException("Target has no native chiseled bookshelf");
    }
}
