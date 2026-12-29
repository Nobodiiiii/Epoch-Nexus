package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import java.util.Objects;
import java.util.UUID;

/** Shared address space for native areas, retained cells and whole columns.
 * A virtual storage port always shadows the exact position of its native counterpart. */
public interface ResourceScope {
    UUID zoneId();
    ZoneBounds bounds();
    String mainInstanceId();
    String targetInstanceId();
    long geometryRevision();
    long scopeEpoch();
    long layoutRevision();

    default UUID portSpace(long position) {
        return bounds().storageSpace(ZoneCells.x(position)>>4,ZoneCells.z(position)>>4);
    }
    default boolean ownsPort(long position,boolean guest) {
        return guest==bounds().ownsBlock(ZoneCells.x(position),ZoneCells.y(position),ZoneCells.z(position));
    }

    record Columns(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                   long scopeEpoch, long layoutRevision) implements ResourceScope {
        public Columns {
            Objects.requireNonNull(zoneId);
            Objects.requireNonNull(bounds);
            BlockBoxManifest.requireInstance(mainInstanceId);
            BlockBoxManifest.requireInstance(targetInstanceId);
            if (bounds.isBlockBox() || mainInstanceId.equals(targetInstanceId) || scopeEpoch < 1 || layoutRevision < 0)
                throw new IllegalArgumentException("Invalid column resource lease");
        }
        @Override public long geometryRevision() { return layoutRevision; }
    }
}
