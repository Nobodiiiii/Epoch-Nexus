package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;

/** Each ordered channel owns its baseline. Cell flips and generated columns use disjoint patches. */
public final class ZoneLayoutPatch {
    private static final int MAX_CELL_PATCH = 128;

    private ZoneLayoutPatch() {}

    private static boolean validCount(int size, long distance) {
        return size <= MAX_CELL_PATCH && size <= distance && ((distance - size) & 1) == 0;
    }

    public static void write(JsonObject data, ZoneBounds previous, long base, ZoneBounds current, long revision) {
        if (previous != null && previous.isBlockBox() && !previous.generated().equals(current.generated())) {
            if (base < revision && previous.cells().equals(current.cells()) && previous.retained().equals(current.retained())
                    && (previous.manual() == current.manual()
                        || previous.manual().writeGeometry().equals(current.manual().writeGeometry()))) {
                data.addProperty("generatedBase",base);
                data.addProperty("generatedDelta",previous.generated().xor(current.generated()).encode());
            } else data.add("boxGeometry", current.writeGeometry());
            return;
        }
        // A flip can remove a retained cell, but cannot introduce a new retained origin.
        if (previous != null && previous.isBlockBox() && base < revision
                && !previous.cells().exceedsChanges(current.cells(), MAX_CELL_PATCH)
                && (previous.retained().equals(current.retained())
                    || previous.retained().intersect(current.cells()).equals(current.retained()))) {
            var changes = previous.cells().changesTo(current.cells());
            if (validCount(changes.size(), revision - base)) {
                var positions = new JsonArray();
                for (var change : changes) positions.add(change.position());
                data.addProperty("cellBase", base);
                data.add("cellChanges", positions);
                return;
            }
        }
        data.add("boxGeometry", current.writeGeometry());
    }

    public static ZoneBounds read(JsonObject data, ZoneBounds previous, long base, long revision, String channel) {
        if (data.has("generatedDelta")) {
            if (data.has("cellChanges") || data.has("boxGeometry") || data.has("columns")
                    || previous == null || !previous.isBlockBox() || !data.has("generatedBase")
                    || !data.get("generatedDelta").isJsonPrimitive() || !data.getAsJsonPrimitive("generatedDelta").isString()
                    || base != data.get("generatedBase").getAsLong() || revision <= base)
                throw new IllegalArgumentException("Missing " + channel + " generated-column base");
            var delta = GeneratedColumns.decode(data.get("generatedDelta").getAsString());
            if (delta.isEmpty()) throw new IllegalArgumentException("Empty " + channel + " generated-column patch");
            return previous.withGenerated(previous.generated().xor(delta));
        }
        if (data.has("cellChanges")) {
            if (data.has("boxGeometry") || data.has("columns") || previous == null || !previous.isBlockBox()
                    || base != data.get("cellBase").getAsLong() || revision <= base)
                throw new IllegalArgumentException("Missing " + channel + " cell patch base");
            var positions = data.getAsJsonArray("cellChanges");
            if (!validCount(positions.size(), revision - base))
                throw new IllegalArgumentException("Invalid " + channel + " cell patch");
            var before = previous.cells();
            var edits = new ArrayList<ZoneCells.Change>(positions.size());
            for (var value : positions) {
                long p = value.getAsBigDecimal().longValueExact();
                edits.add(new ZoneCells.Change(p, !before.contains(p)));
            }
            return edits.isEmpty() ? previous : previous.withCells(before.apply(edits));
        }
        if (data.has("boxGeometry")) {
            var bounds = ZoneBounds.readGeometry(data.getAsJsonObject("boxGeometry"));
            if (previous != null) previous.generated().requireCompatible(bounds.generated());
            return bounds;
        }
        return ZoneBounds.read(data.getAsJsonArray("columns"), -64, 320);
    }
}
