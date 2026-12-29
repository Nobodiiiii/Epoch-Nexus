package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.JukeboxPayloads;
import java.io.IOException;
import java.util.Objects;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.RecordItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.JukeboxBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;

/** Restore a jukebox through native NBT without invoking the playable insertion event. */
final class NativeJukeboxRecord {
    private NativeJukeboxRecord() {}

    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        if (entity instanceof JukeboxBlockEntity && entity.getBlockState().getValue(JukeboxBlock.HAS_RECORD))
            throw new IOException("Occupied jukebox has no record payload");
    }

    static void capture(CompoundTag payload) throws Exception {
        if (payload.contains("RecordItem", Tag.TAG_COMPOUND))
            payload.put("RecordItem", portableRecord(payload.getCompound("RecordItem")));
    }

    static void read(JukeboxBlockEntity jukebox, CompoundTag payload, Level level) throws Exception {
        boolean occupied = jukebox.getBlockState().getValue(JukeboxBlock.HAS_RECORD);
        if (occupied != payload.contains("RecordItem")) throw new IOException("Jukebox state disagrees with its record");

        CompoundTag expected = payload.copy();
        CompoundTag projected = payload.copy();
        RecordItem record = null;
        if (occupied) {
            if (!payload.contains("RecordItem", Tag.TAG_COMPOUND)) throw new IOException("Invalid jukebox record payload");
            CompoundTag portable = portableRecord(payload.getCompound("RecordItem"));
            expected.put("RecordItem", portable);
            CompoundTag nativeRecord = ModernItems.project(portable,ItemTransfer.destination(level)).requireNative();
            ItemStack item = ItemStack.of(nativeRecord.copy());
            if (!(item.getItem() instanceof RecordItem disc) || !NativeJukeboxes.accepts(item))
                throw new IOException("Target jukebox cannot use its record");
            record = disc;
            projected.put("RecordItem", nativeRecord);
        } else if (!NativeJukeboxes.record(jukebox).isEmpty()) {
            // Both native loaders leave the slot untouched when the key is absent.
            projected.put("RecordItem", new CompoundTag());
        }
        NativeJukeboxes.verifyPlayback(projected, record);

        Tag expectedClock = expected.getCompound("ForgeData").get(JukeboxPayloads.CLOCK);
        if (expectedClock == null && !projected.contains("ForgeData")
                && jukebox.saveWithFullMetadata().getCompound("ForgeData").contains(JukeboxPayloads.CLOCK)) {
            // A reused native tile must not retain a previous authority's otherwise absent clock.
            projected.put("ForgeData", new CompoundTag());
        }
        jukebox.load(projected);
        if (occupied == NativeJukeboxes.record(jukebox).isEmpty()) throw new IOException("Native jukebox changed its record presence");
        CompoundTag saved = jukebox.saveWithFullMetadata();
        capture(saved);
        if (!Objects.equals(expectedClock, saved.getCompound("ForgeData").get(JukeboxPayloads.CLOCK))
                || !Nexus.preservesNbt(expected, saved))
            throw new IOException("Native jukebox changed its record or playback clocks");
    }

    private static CompoundTag portableRecord(CompoundTag item) throws Exception {
        if (!item.contains("Count", Tag.TAG_BYTE) || item.getByte("Count") != 1 || item.contains("Slot"))
            throw new IOException("A jukebox holds one record without a slot index");
        return ItemTransfer.original(item);
    }
}
