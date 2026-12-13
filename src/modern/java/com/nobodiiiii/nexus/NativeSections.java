package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.SectionEvidence;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.nbt.*;

/** Compare native palette and tile records from the same serialization that triggered the save. */
final class NativeSections {
    static SectionEvidence evidence(CompoundTag column, int first, int end) throws IOException {
        if (!column.contains("sections", 9)) return null;
        Map<Integer, CompoundTag> records = new HashMap<>();
        ListTag sections = column.getList("sections", 10);
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag nativeSection = sections.getCompound(i);
            int y = nativeSection.getByte("Y");
            if (y < first || y >= end) continue;
            CompoundTag record = new CompoundTag();
            if (nativeSection.contains("block_states")) record.put("block_states", nativeSection.get("block_states"));
            if (nativeSection.contains("biomes")) record.put("biomes", nativeSection.get("biomes"));
            if (records.put(y, record) != null) return null;
        }
        ListTag tiles = column.getList("block_entities", 10);
        for (int i = 0; i < tiles.size(); i++) {
            CompoundTag tile = tiles.getCompound(i);
            if (!tile.contains("y", 99) || !tile.contains("x", 99) || !tile.contains("z", 99)) return null;
            int y = tile.getInt("y");
            if ((y >> 4) < first || (y >> 4) >= end) return null;
            CompoundTag record = records.computeIfAbsent(y >> 4, unused -> new CompoundTag());
            int index = (y & 15) * 256 + (tile.getInt("z") & 15) * 16 + (tile.getInt("x") & 15);
            String key = Integer.toString(index);
            if (record.contains(key)) return null;
            record.put(key, tile);
        }
        Map<Integer, byte[]> encoded = new HashMap<>();
        long size = 0;
        for (Map.Entry<Integer, CompoundTag> section : records.entrySet()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            NbtIo.write(section.getValue(), new DataOutputStream(bytes));
            size += bytes.size();
            if (size > 8L * 1024 * 1024) return null;
            encoded.put(section.getKey(), bytes.toByteArray());
        }
        return new SectionEvidence(first, end, encoded);
    }

    private NativeSections() {}
}
