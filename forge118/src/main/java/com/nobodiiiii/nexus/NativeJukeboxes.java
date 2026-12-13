package com.nobodiiiii.nexus;

import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.RecordItem;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;

final class NativeJukeboxes {
    private NativeJukeboxes() {}

    static ItemStack record(JukeboxBlockEntity jukebox) { return jukebox.getRecord(); }

    static boolean accepts(ItemStack item) { return true; }

    static void verifyPlayback(CompoundTag payload, RecordItem record) throws IOException {
        if (payload.contains("IsPlaying") || payload.contains("RecordStartTick") || payload.contains("TickCount"))
            throw new IOException("Target jukebox has no native playback clocks");
    }
}
