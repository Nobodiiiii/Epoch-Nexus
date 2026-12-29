package com.nobodiiiii.nexus;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.chunk.DataLayer;

/** Exercise the NBT visible to native light loaders on either side of revision admission. */
public final class ZoneLightCacheTest {
    public static void main(String[] args) {
        var vanilla = sample(true);
        StreamingWorld.isolateCachedLighting(vanilla, true);
        hidden(vanilla);
        var queue = StreamingWorld.finishCachedLighting(vanilla, true);
        check(queue != null && queue.size() == 2, "Vanilla cache did not reach the queue");
        check(queue.getCompound(0).getByte("Y") == -4 && queue.getCompound(0).getByteArray("BlockLight")[0] == 37
            && queue.getCompound(1).getByteArray("SkyLight")[0] == 92, "Vanilla section samples changed");
        hidden(vanilla);
        check(StreamingWorld.finishCachedLighting(vanilla, true) == null, "Cache admitted twice");

        var opaque = sample(false);
        var original = opaque.copy();
        StreamingWorld.isolateCachedLighting(opaque, true);
        hidden(opaque);
        check(StreamingWorld.finishCachedLighting(opaque, true) == null, "False marker became vanilla light");
        check(opaque.equals(original), "Native reader lost cache data or metadata");

        for (boolean marker : new boolean[]{true, false}) {
            var stale = sample(marker);
            StreamingWorld.isolateCachedLighting(stale, true);
            reject(stale, false);
            var replaced = sample(marker);
            StreamingWorld.isolateCachedLighting(replaced, false);
            reject(replaced, true);
            var moved = sample(marker);
            StreamingWorld.isolateCachedLighting(moved, true);
            sections(moved).getCompound(1).putByte("Y", (byte) 7);
            reject(moved, true);
            var broken = sample(marker);
            sections(broken).getCompound(1).putByteArray("SkyLight", new byte[1]);
            StreamingWorld.isolateCachedLighting(broken, true);
            reject(broken, true);
        }
        var absent = sample(false);
        absent.remove("isLightOn");
        StreamingWorld.isolateCachedLighting(absent, true);
        reject(absent, true);
        System.out.println("Zone light cache isolation passed");
    }

    private static CompoundTag sample(boolean marker) {
        var tag = new CompoundTag();
        tag.putBoolean("isLightOn", marker);
        var sections = new ListTag();
        for (int i = 0; i < 2; i++) {
            var section = new CompoundTag();
            section.putByte("Y", (byte) (i - 4));
            section.putInt("nativeMetadata", i + 1);
            byte[] data = new byte[DataLayer.SIZE];
            data[0] = (byte) (i == 0 ? 37 : 92);
            section.putByteArray(i == 0 ? "BlockLight" : "SkyLight", data);
            sections.add(section);
        }
        tag.put("sections", sections);
        return tag;
    }

    private static ListTag sections(CompoundTag tag) { return tag.getList("sections", Tag.TAG_COMPOUND); }

    private static void reject(CompoundTag tag, boolean admitted) {
        check(StreamingWorld.finishCachedLighting(tag, admitted) == null, "Unexpected vanilla queue");
        hidden(tag);
    }

    private static void hidden(CompoundTag tag) {
        check(!tag.contains("isLightOn"), "A presence-based loader could accept an empty cache");
        for (Tag part : sections(tag)) {
            var section = (CompoundTag) part;
            check(!section.contains("BlockLight") && !section.contains("SkyLight"), "Premature light data");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
