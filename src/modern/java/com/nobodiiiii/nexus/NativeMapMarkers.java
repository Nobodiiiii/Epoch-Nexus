package com.nobodiiiii.nexus;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.HashMap;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/** Both map codecs index decorations by position. Neither guarantees the list order. */
final class NativeMapMarkers {
    private NativeMapMarkers() {}

    static boolean preserved(CompoundTag source, CompoundTag saved) {
        for (String group : List.of("banners", "frames")) {
            var expected = source.getList(group, Tag.TAG_COMPOUND);
            var actual = saved.getList(group, Tag.TAG_COMPOUND);
            if (expected.size() != actual.size() || source.contains(group) && !expected.equals(source.get(group))) return false;
            var positions = new HashMap<Tag, CompoundTag>();
            for (Tag value : actual) {
                var row = (CompoundTag)value;
                if (positions.put(row.get("Pos"), row) != null) return false;
            }
            for (Tag value : expected) {
                var row = (CompoundTag)value;
                if (!row.contains("Pos", Tag.TAG_COMPOUND)) return false;
                var nativeRow = positions.remove(row.get("Pos"));
                if (nativeRow == null || row.contains("Name") != nativeRow.contains("Name")) return false;
                if (row.contains("Name")) {
                    if (!text(JsonParser.parseString(row.getString("Name"))).equals(text(JsonParser.parseString(nativeRow.getString("Name"))))) return false;
                    nativeRow.putString("Name", row.getString("Name"));
                }
                if (!Nexus.preservesNbt(row, nativeRow)) return false;
            }
            if (source.contains(group)) saved.put(group, expected);
        }
        return Nexus.preservesNbt(source, saved);
    }

    // A literal chat component is encoded as a string in 1.21 and an object in Forge.
    private static JsonElement text(JsonElement value) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            var object = new JsonObject();
            object.add("text", value);
            return object;
        }
        if (value.isJsonObject() && value.getAsJsonObject().has("extra")) {
            var parts = value.getAsJsonObject().getAsJsonArray("extra");
            for (int i = 0; i < parts.size(); i++) parts.set(i, text(parts.get(i)));
        }
        return value;
    }
}
