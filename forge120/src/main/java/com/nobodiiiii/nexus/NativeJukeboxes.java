package com.nobodiiiii.nexus;

import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.RecordItem;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;

final class NativeJukeboxes {
    private NativeJukeboxes() {}

    static ItemStack record(JukeboxBlockEntity jukebox) { return jukebox.getFirstItem(); }

    static boolean accepts(ItemStack item) { return item.is(ItemTags.MUSIC_DISCS); }

    static void verifyPlayback(CompoundTag payload, RecordItem record) throws IOException {
        if (!payload.contains("IsPlaying") && !payload.contains("RecordStartTick") && !payload.contains("TickCount")) return;
        if (!payload.contains("IsPlaying", Tag.TAG_BYTE) || !payload.contains("RecordStartTick", Tag.TAG_LONG)
                || !payload.contains("TickCount", Tag.TAG_LONG)) throw new IOException("Incomplete native jukebox playback clocks");

        long start = payload.getLong("RecordStartTick"), now = payload.getLong("TickCount");
        byte playing = payload.getByte("IsPlaying");
        if ((playing != 0 && playing != 1) || start < 0 || now < start || (record != null && now == Long.MAX_VALUE))
            throw new IOException("Invalid native jukebox playback clocks");
        if (playing == 1) {
            if (record == null || record.getClass() != RecordItem.class || record.getLengthInTicks() <= 0)
                throw new IOException("No verified playable record for an active jukebox");
            long nativeStopDelay = (long) record.getLengthInTicks() + 20L;
            if (start > Long.MAX_VALUE - nativeStopDelay || now - start > nativeStopDelay)
                throw new IOException("Active jukebox is beyond its native stop time");
        }
    }
}
