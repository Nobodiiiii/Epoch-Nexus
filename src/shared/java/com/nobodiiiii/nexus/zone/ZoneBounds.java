package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Whole columns own X/Z at every altitude. Their finite Y range describes native storage only. */
public sealed class ZoneBounds {
    public static final int MAX_COLUMNS = 64;
    public static final int MAX_BOX_BLOCKS = 1_048_576;
    public static final int MIN_BOX_Y = -64, MAX_BOX_Y = 320;
    public enum Kind { COLUMNS, BLOCK_BOX }
    public enum RegionRelation { OUTSIDE, INSIDE, MIXED }

    /** Keep the diagnostic available to non-UI callers, and localize it at the client. */
    public static final class SelectionError extends IllegalArgumentException {
        private final String key;
        private final Object[] args;

        public SelectionError(String key, String diagnostic, Object... args) {
            super(String.format(java.util.Locale.ROOT, diagnostic, args));
            this.key = "epoch_nexus.tuner." + key;
            this.args = args;
        }

        public String text(java.util.function.BiFunction<String, Object[], String> language) {
            return language.apply(key, args);
        }
    }

    public final int minChunkX, maxChunkX, minChunkZ, maxChunkZ, minY, maxY;
    public final int minX, maxX, minZ, maxZ;
    private final Set<ChunkKey> columns;
    private final long[] columnLookup;
    private boolean[] mixed;
    private GeneratedColumns mixedGenerated = GeneratedColumns.EMPTY;
    private volatile GeneratedColumns boundaryColumns;
    // Only a clipped ordinary selection has a wider source interval. Keep it
    // through the sealed transaction so retries clear precisely the requested Y.
    private int requestedFloor, requestedCeiling;
    public enum WorkMode { AIR_ONLY, MATERIALS }
    private WorkMode workArea;
    private UUID plotId;
    private volatile ZoneBounds playerSpace;
    private final List<Edge> edges;
    private volatile ZoneSpatialIndex spatial, clipped;
    private volatile int[] envelopes;
    private volatile List<ZoneBounds> composite;

    /** Conservative render bounds of occupied pages. Identical touching X/Z
     * footprints form one vertical run. Never bridge a gap, skip full columns
     * (their infinite caps are handled separately), or change the owner mask. */
    final int[] envelopes() {
        var ready = envelopes;
        if (ready != null) return ready;
        var index = spatial();
        int[] result = new int[6 * index.sections().size()];
        int end = 0;
        for (var column : columns()) {
            if (wholeColumnAt(column.x,column.z)) continue;
            for (int y=minY>>4; y<=(maxY-1)>>4; y++) {
                var page = index.slice(column.x,y,column.z);
                if (page == null || page.count(true) == 0) continue;
                if (end != 0 && result[end-6] == page.minX() && result[end-5] == page.minZ()
                        && result[end-4] == page.maxX() && result[end-3] == page.maxZ()
                        && result[end-1] == page.minY()) {
                    result[end-1] = page.maxY();
                    continue;
                }
                result[end++] = page.minX(); result[end++] = page.minZ();
                result[end++] = page.maxX(); result[end++] = page.maxZ();
                result[end++] = page.minY(); result[end++] = page.maxY();
            }
        }
        if (end < result.length) result = java.util.Arrays.copyOf(result,end);
        return envelopes = result;
    }

    public ZoneBounds(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, int minY, int maxY) {
        this(rectangle(minChunkX, maxChunkX, minChunkZ, maxChunkZ), minY, maxY);
    }

    public ZoneBounds(Collection<ChunkKey> columns, int minY, int maxY) {
        this(columns, minY, maxY, null);
    }

    private record HorizontalBox(int minX, int maxX, int minZ, int maxZ) {}

    private ZoneBounds(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box) {
        if (columns.isEmpty() && box == null || columns.size() > MAX_COLUMNS || minY >= maxY)
            throw new IllegalArgumentException("时区列数须为 1 至 " + MAX_COLUMNS + "，且高度范围必须有效");
        this.columns = Collections.unmodifiableSet(new LinkedHashSet<>(columns));
        // Allocate once per shape. Runtime membership uses primitive keys, including sparse column shapes.
        columnLookup = new long[Integer.highestOneBit(Math.max(1,this.columns.size())) * 4];
        int west = Integer.MAX_VALUE, east = Integer.MIN_VALUE, north = west, south = east;
        for (ChunkKey column : this.columns) {
            west = Math.min(west, column.x);
            east = Math.max(east, column.x);
            north = Math.min(north, column.z);
            south = Math.max(south, column.z);
            int index = columnIndex(column.x, column.z);
            while (columnLookup[index] != 0) index = (index + 1) & (columnLookup.length - 1);
            columnLookup[index] = columnKey(column.x, column.z);
        }
        if (columns.isEmpty()) {
            west = box.minX >> 4; east = (box.maxX-1) >> 4;
            north = box.minZ >> 4; south = (box.maxZ-1) >> 4;
        }
        minChunkX = west;
        maxChunkX = east + 1;
        minChunkZ = north;
        maxChunkZ = south + 1;
        minX = box == null ? minChunkX * 16 : box.minX;
        maxX = box == null ? maxChunkX * 16 : box.maxX;
        minZ = box == null ? minChunkZ * 16 : box.minZ;
        maxZ = box == null ? maxChunkZ * 16 : box.maxZ;
        this.minY = minY;
        this.maxY = maxY;
        requestedFloor = minY;
        requestedCeiling = maxY;
        edges = List.copyOf(box == null ? buildPerimeter() : buildBoxPerimeter());
    }

    public Kind kind() { return Kind.COLUMNS; }
    /** Shared by rendering, native ownership and proxy projection. Draft selections stay cheap. */
    public final ZoneSpatialIndex spatial() {
        var cached = spatial;
        if (cached == null) synchronized (this) {
            cached = spatial;
            if (cached == null) spatial = cached = new ZoneSpatialIndex(this, MIN_BOX_Y, MAX_BOX_Y);
        }
        return cached;
    }

    public final ZoneSpatialIndex spatial(int floor, int ceiling) {
        floor = Math.max(MIN_BOX_Y, floor);
        ceiling = Math.min(MAX_BOX_Y, ceiling);
        if (floor == MIN_BOX_Y && ceiling == MAX_BOX_Y) return spatial();
        var cached = clipped;
        if (cached != null && cached.floor == floor && cached.ceiling == ceiling) return cached;
        cached = cells().isEmpty() ? new ZoneSpatialIndex(this, floor, ceiling)
            : terrain().spatial(floor, ceiling).edit(ZoneCells.EMPTY, cells(), terrain());
        clipped = cached;
        return cached;
    }
    public boolean isBlockBox() { return false; }
    public List<ZoneBounds> parts() { return List.of(); }
    /** Rectangles for clipping and model discovery only. The persisted parts keep their own IDs. */
    public List<ZoneBounds> renderParts() { return parts(); }

    /** GPU planes for manual terrain only. The bit plane path supplies mixed cells.
     * Outlines, selections, work reservations and player crossings keep their original faces. */
    public final List<ZoneBounds> compositeParts() {
        if (terrain() != this) return terrain().compositeParts();
        var ready = composite;
        if (ready != null) return ready;
        var source = renderParts();
        if (source.size() < 2) return source;
        // union() validates disjointness. Equal volumes therefore prove that
        // these boxes tile the entire envelope, even with irregular cuts.
        if (!hasWholeColumns()) {
            long total = 0;
            for (var part : source) total += part.volume();
            if (total == volume()) return composite = List.of(this);
        }
        var result = new ArrayList<>(source);
        // At most 64 parts, once per layout. Never extend a native column's
        // open Y faces onto an adjacent finite selection.
        for (int i=0; i<result.size(); i++) {
            var a = result.get(i);
            if (a.isChunkPart()) continue;
            for (int j=0; j<i; j++) {
                var b = result.get(j);
                if (b.isChunkPart()) continue;
                int x = Math.min(a.minX,b.minX), y = Math.min(a.minY,b.minY), z = Math.min(a.minZ,b.minZ);
                int endX = Math.max(a.maxX,b.maxX), endY = Math.max(a.maxY,b.maxY), endZ = Math.max(a.maxZ,b.maxZ);
                if ((long)(endX-x)*(endY-y)*(endZ-z) != a.volume()+b.volume()) continue;
                var keys = rectangle(x>>4, ((endX-1)>>4)+1, z>>4, ((endZ-1)>>4)+1);
                result.set(j, new BlockBox(keys,y,endY,new HorizontalBox(x,endX,z,endZ)));
                result.remove(i);
                i = j-1;
                break;
            }
        }
        return composite = result.size() == source.size() ? source : List.copyOf(result);
    }

    private long volume() { return (long)(maxX-minX)*(maxY-minY)*(maxZ-minZ); }
    public UUID partId() { return null; }
    public boolean isChunkPart() { return false; }
    public GeneratedColumns generated() { return GeneratedColumns.EMPTY; }
    /** The finite, explicitly selected geometry, without generated columns or individual cells. */
    public ZoneBounds manual() { return this; }

    /** Only the first allocation needs the owning dimension's native height.
     * Later additions, edits and patches carry it with the region bitmaps. */
    public final ZoneBounds withGenerated(GeneratedColumns columns,int floor,int ceiling) {
        return withGenerated(columns.withHeight(floor,ceiling));
    }

    public final ZoneBounds withGenerated(GeneratedColumns columns) {
        if (!isBlockBox()) throw new IllegalArgumentException("原生生成列需要方块盒挂载");
        if (generated().equals(columns)) return this;
        var base = manual();
        if (columns.isEmpty()) return base.withCells(cells(),retained());
        generated().requireCompatible(columns);
        if (!base.empty() && (base.minY < columns.minY() || base.maxY > columns.maxY()))
            throw new IllegalArgumentException("手工时区超出生成端原生高度");
        if (base.hasWholeColumns()) for (var part : base.parts()) if (part.isChunkPart()
                && (part.minY != columns.minY() || part.maxY != columns.maxY()))
            throw new IllegalArgumentException("手工整列与生成列的原生高度不一致");
        for (var column : base.columns()) if (columns.contains(column.x,column.z))
            throw new IllegalArgumentException("生成列与已有手工时区重叠 " + column);
        ZoneBounds result = new BlockBox(base.columns(), columns.minY(), columns.maxY(),
            new HorizontalBox(base.minX,base.maxX,base.minZ,base.maxZ),base.parts(),null,false,
            null,ZoneCells.EMPTY,ZoneCells.EMPTY,base,columns);
        var old = terrain().spatial;
        if (old != null) result.spatial = old.withGenerated(columns);
        var limited = terrain().clipped;
        if (cells().isEmpty()) {
            if (limited != null) result.clipped = limited.withGenerated(columns);
            return result;
        }
        var mixed = result.withCells(cells(),retained(),spatial == null ? null : spatial.withGenerated(columns));
        if (limited != null) result.clipped = limited.withGenerated(columns);
        var previous = clipped;
        if (previous != null) mixed.clipped = previous.withGenerated(columns);
        return mixed;
    }

    // Re-create an addressable part only for selection/release. The containing
    // world and mount supply the namespace, the low bits preserve signed X/Z.
    private static final long GENERATED_ID = 0x4e585f434f4c8001L;
    private static UUID generatedId(int cx,int cz) {
        return new UUID(GENERATED_ID,((long)cx << 32) | (cz & 0xffffffffL));
    }
    public final ZoneBounds generatedPart(int cx, int cz) {
        var columns = generated();
        return columns.contains(cx,cz)
            ? fullColumn(new ChunkKey(cx,cz),columns.minY(),columns.maxY(),generatedId(cx,cz)) : null;
    }
    public final boolean isGeneratedPart() {
        return isChunkPart() && partId() != null && partId().equals(generatedId(minChunkX,minChunkZ));
    }
    /** Unlike ownsColumn, this never matches a column merely touched by a box or a single cell. */
    public final boolean wholeColumnAt(int cx, int cz) {
        if (generated().contains(cx,cz)) return true;
        if (cx < minChunkX || cx >= maxChunkX || cz < minChunkZ || cz >= maxChunkZ) return false;
        int slot = columnSlot(cx, cz);
        return columnLookup[slot] != 0 && (!isBlockBox() || columnLookup[slot] < 0);
    }
    public final boolean wholeAt(int x, int z) { return wholeColumnAt(x >> 4, z >> 4); }
    /** The column lease stays unbounded even when individual blocks belong to another instance. */
    public final boolean solidColumnAt(int cx, int cz) {
        if (generated().contains(cx,cz)) return !mixedGenerated.contains(cx,cz);
        return wholeColumnAt(cx,cz) && (mixed == null || !mixed[columnSlot(cx,cz)]);
    }
    public boolean hasWholeColumns() { return true; }
    /** The editable regions used for ownership and migration, including work areas. */
    public ZoneBounds terrain() { return this; }
    public final boolean isWorkArea() { return workArea != null; }
    public final boolean takesMaterials() { return workArea == WorkMode.MATERIALS; }
    public final UUID plotId() { return plotId; }

    /** Stable logical subspace of an explicitly assigned storage column. Poses never enter the key. */
    public final UUID storageSpace(int cx,int cz) {
        if (!isBlockBox() || !ownsColumn(cx,cz)) return null;
        for (var part : terrain().parts()) if (part.plotId!=null && part.ownsColumn(cx,cz)) return part.plotId;
        return null;
    }
    public final boolean blockOnly() { return isWorkArea() || plotId != null; }

    private ZoneBounds copyPartGeometry(UUID id, boolean chunk) {
        ZoneBounds copy = new BlockBox(columns, minY, maxY, new HorizontalBox(minX, maxX, minZ, maxZ), null, id, chunk);
        // The native pair may have clipped the height. Keep the original selection
        // when changing a part's identity, work mode or plot.
        copy.requestedFloor = requestedFloor;
        copy.requestedCeiling = requestedCeiling;
        return copy;
    }

    /** A moving plot uses fixed storage coordinates. Its physical pose belongs solely to the host. */
    public final ZoneBounds onPlot(UUID id) {
        if (id == null || !isBlockBox() || !cells().isEmpty() || isChunkPart() || parts().size() != 1
                || plotId != null && !plotId.equals(id))
            throw new IllegalArgumentException("子世界需要独立的有限选区");
        ZoneBounds result = copyPartGeometry(partId(), false);
        result.workArea = workArea;
        result.plotId = id;
        return result;
    }

    /** Block-only reservation for native machines and their future writes into air. */
    public final ZoneBounds asWorkArea() { return asWorkArea(WorkMode.AIR_ONLY); }

    public final ZoneBounds asWorkArea(WorkMode mode) {
        java.util.Objects.requireNonNull(mode);
        if (!isBlockBox() || !cells().isEmpty() || isChunkPart() || parts().size() != 1)
            throw new IllegalArgumentException("工作范围需要一个有限选区");
        if (mode == workArea) return this;
        ZoneBounds result = copyPartGeometry(partId(), false);
        result.workArea = mode;
        result.plotId = plotId;
        return result;
    }

    /** Only these parts transfer the player and control the environment. */
    public final ZoneBounds playerSpace() {
        if (terrain() != this) return terrain().playerSpace();
        if (!isBlockBox() || empty()) return this;
        var result = playerSpace;
        if (result == null) {
            var selected = new ArrayList<ZoneBounds>();
            for (var part : parts()) if (!part.blockOnly()) selected.add(part);
            result = selected.size() == parts().size() ? this : (selected.isEmpty()
                ? emptyBox(minX,minY,minZ) : union(selected)).withGenerated(generated());
            playerSpace = result;
        }
        return result;
    }
    public ZoneCells cells() { return ZoneCells.EMPTY; }
    /** Unsupported blocks stay in their native instance in either transfer direction. */
    public ZoneCells retained() { return ZoneCells.EMPTY; }
    public final boolean hasPlacements() { return cells().size() != retained().size(); }
    public final boolean hasPlacements(ZoneBounds part) {
        return hasPlacements() && cells().subtract(retained()).overlaps(part);
    }
    public boolean empty() { return isBlockBox() && parts().isEmpty(); }

    /** A peer can serve inventory and future placements without claiming the spawn point. */
    public static ZoneBounds emptyBox(int x, int y, int z) {
        var anchor = blockBox(x, y, z, x, y, z);
        return new BlockBox(anchor.columns, y, y + 1, new HorizontalBox(x, x + 1, z, z + 1), List.of(), null, false);
    }

    public final ZoneBounds withCells(ZoneCells next) {
        return withCells(next, retained().intersect(next));
    }

    public final ZoneBounds withCells(ZoneCells next, ZoneCells home) {
        return withCells(next,home,null);
    }

    private ZoneBounds withCells(ZoneCells next, ZoneCells home, ZoneSpatialIndex reused) {
        if (!isBlockBox()) throw new IllegalArgumentException("单方块时区需要原生存档");
        var base = terrain();
        if (base.hasWholeColumns()) for (var key : next.sections()) {
            if (!base.generated().isEmpty() && !base.generated().includes(key.y()))
                throw new IllegalArgumentException("单格超出生成端原生高度");
            if (!base.wholeColumnAt(key.x(),key.z()) || base.generated().contains(key.x(),key.z())) continue;
            var nativePage = base.spatial().slice(key);
            if (nativePage == null || nativePage.count(true) != ZoneSpatialIndex.CELLS)
                throw new IllegalArgumentException("单格超出整列的原生高度");
        }
        if (!home.subsetOf(next)) throw new IllegalArgumentException("保留方块缺少单格归属");
        if (next.isEmpty()) return base;
        if (next == cells() && home == retained()) return this;
        var index = reused == null ? spatial().edit(cells(), next, base) : reused;
        var columns = new LinkedHashSet<ChunkKey>(base.columns());
        int minX = Integer.MAX_VALUE, minY = minX, minZ = minX;
        int maxX = Integer.MIN_VALUE, maxY = maxX, maxZ = maxX;
        for (var column : index.projectionColumns()) if (index.volume(column.x,column.z) > 0
                && !base.generated().contains(column.x,column.z)) columns.add(column);
        for (var slice : index.sections()) if (slice.count(true) > 0
                && !base.generated().contains(slice.section.x(),slice.section.z())) {
            minX = Math.min(minX, slice.minX()); minY = Math.min(minY, slice.minY()); minZ = Math.min(minZ, slice.minZ());
            maxX = Math.max(maxX, slice.maxX()); maxY = Math.max(maxY, slice.maxY()); maxZ = Math.max(maxZ, slice.maxZ());
        }
        if (!base.empty() || minX == Integer.MAX_VALUE) {
            minX = Math.min(minX,base.minX); minY = Math.min(minY,base.minY); minZ = Math.min(minZ,base.minZ);
            maxX = Math.max(maxX,base.maxX); maxY = Math.max(maxY,base.maxY); maxZ = Math.max(maxZ,base.maxZ);
        }
        ZoneBounds result = new BlockBox(columns, minY, maxY, new HorizontalBox(minX, maxX, minZ, maxZ),
            base.parts(), null, false, base, next, home);
        result.spatial = index;
        if (base.hasWholeColumns()) {
            result.mixed = new boolean[result.columnLookup.length];
            var mixedColumns = new ArrayList<ChunkKey>();
            for (var key : next.sections()) if (base.wholeColumnAt(key.x(),key.z())) {
                if (base.generated().contains(key.x(),key.z())) mixedColumns.add(new ChunkKey(key.x(),key.z()));
                else result.mixed[result.columnSlot(key.x(),key.z())] = true;
            }
            if (!mixedColumns.isEmpty()) result.mixedGenerated = GeneratedColumns.EMPTY.add(mixedColumns);
        }
        var previous = clipped;
        if (previous != null) result.clipped = previous.edit(cells(),next,base);
        return result;
    }

    public ZoneBounds identified(UUID id, boolean chunk) {
        if (chunk && blockOnly()) throw new IllegalArgumentException("工作范围或子世界不能作为整列");
        if (!isBlockBox() || !cells().isEmpty() || parts().size() != 1 || id == null || chunk &&
            (columns.size() != 1 || maxX - minX != 16 || maxZ - minZ != 16))
            throw new IllegalArgumentException("无效的时区范围");
        ZoneBounds tagged = copyPartGeometry(id, chunk);
        tagged.workArea = workArea;
        tagged.plotId = plotId;
        return tagged;
    }

    /** Parts retain their individual faces and identities, including adjacent chunks. */
    public static ZoneBounds union(List<ZoneBounds> parts) {
        if (parts.isEmpty() || parts.size() > MAX_COLUMNS) throw new IllegalArgumentException("时区数量须为 1 至 " + MAX_COLUMNS);
        var columns = new LinkedHashSet<ChunkKey>();
        var ids = new LinkedHashSet<UUID>();
        int x = Integer.MAX_VALUE, y = x, z = x, endX = Integer.MIN_VALUE, endY = endX, endZ = endX;
        for (int i = 0; i < parts.size(); i++) {
            var b = parts.get(i);
            if (!b.cells().isEmpty() || !b.generated().isEmpty() || b.parts().size() != 1 || b.partId() != null && !ids.add(b.partId()))
                throw new IllegalArgumentException("无效或重复的时区");
            for (int j = 0; j < i; j++)
                if (!ZoneInteractionRules.clearOfBox(parts.get(j), b.minX, b.isChunkPart() ? MIN_BOX_Y : b.minY,
                        b.minZ, b.maxX, b.isChunkPart() ? MAX_BOX_Y : b.maxY, b.maxZ))
                    throw new IllegalArgumentException("选区与已有时区重叠");
            columns.addAll(b.columns());
            if (columns.size() > MAX_COLUMNS) throw new IllegalArgumentException("时区合计最多覆盖 " + MAX_COLUMNS + " 个区块列");
            x = Math.min(x, b.minX); y = Math.min(y, b.minY); z = Math.min(z, b.minZ);
            endX = Math.max(endX, b.maxX); endY = Math.max(endY, b.maxY); endZ = Math.max(endZ, b.maxZ);
        }
        return parts.size() == 1 ? parts.get(0) : new BlockBox(columns, y, endY,
            new HorizontalBox(x, endX, z, endZ), List.copyOf(parts), null, false);
    }

    public ZoneBounds partAt(double x, double y, double z) {
        if (!cells().isEmpty() && !contains(x,y,z)) return null;
        if (!generated().isEmpty() && Double.isFinite(x) && Double.isFinite(z)) {
            var part = generatedPart(chunk(x),chunk(z));
            if (part != null) return part;
        }
        for (var part : terrain().parts()) if (part.contains(x, y, z)) return part;
        if (!cells().isEmpty()) return singleBlock((int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z));
        return null;
    }

    /** No physical cuboid expansion on join, even when there is no player space. */
    public final ZoneBounds observerAnchor() {
        var space = playerSpace();
        if (!space.empty() && space.isBlockBox()) {
            if (!space.parts().isEmpty()) return space.parts().get(0);
            var first = space.generated().first();
            return space.generatedPart(first.x,first.z);
        }
        if (cells().isEmpty()) return terrain().empty() || !isBlockBox() ? terrain() : terrain().parts().get(0);
        for (var page : spatial().sections()) {
            int i = page.next(true,0);
            if (i >= 0) return singleBlock(page.section.blockX(i),page.section.blockY(i),page.section.blockZ(i));
        }
        return terrain().empty() ? terrain() : terrain().parts().get(0);
    }

    private static ZoneBounds singleBlock(int x, int y, int z) {
        return blockBox(x,y,z,x,y,z);
    }

    public static ZoneBounds fullColumn(ChunkKey chunk, int floor, int ceiling) {
        return fullColumn(chunk, floor, ceiling, null);
    }

    public static ZoneBounds nativeColumn(ChunkKey chunk, String ownerVersion, UUID id) {
        GameVersion.require(ownerVersion);
        var height = GameVersion.height(ownerVersion);
        return fullColumn(chunk, height.minY(), height.maxY(), id);
    }

    private static ZoneBounds fullColumn(ChunkKey chunk, int floor, int ceiling, UUID id) {
        if (floor < MIN_BOX_Y || ceiling > MAX_BOX_Y || floor >= ceiling) throw new IllegalArgumentException("无效区块高度");
        int x = chunk.x * 16, z = chunk.z * 16;
        return new BlockBox(List.of(chunk), floor, ceiling, new HorizontalBox(x, x + 16, z, z + 16), null, id, true);
    }

    public final int requestedFloor() { return requestedFloor; }
    public final int requestedCeiling() { return requestedCeiling; }

    /** A column takes the owner's full height. An explicit box keeps only the shared interval. */
    public ZoneBounds forNativePair(String host, String guest) {
        var height = GameVersion.sharedHeight(host, guest);
        if (isChunkPart()) return nativeColumn(columns().iterator().next(), guest, partId());
        if (!isBlockBox() || !cells().isEmpty() || parts().size() != 1 || requestedFloor < GameVersion.height(host).minY()
                || requestedCeiling > GameVersion.height(host).maxY()) throw new IllegalArgumentException("选区超出主端建造高度");
        int floor = Math.max(requestedFloor,height.minY()), ceiling = Math.min(requestedCeiling,height.maxY());
        if (floor >= ceiling) throw new IllegalArgumentException("选区没有可建立的时区高度");
        if (isWorkArea() && (floor != requestedFloor || ceiling != requestedCeiling))
            throw new IllegalArgumentException("工作范围必须位于两个版本的共同建造高度内");
        if (floor == minY && ceiling == maxY) return this;
        ZoneBounds clipped = new BlockBox(columns,floor,ceiling,new HorizontalBox(minX,maxX,minZ,maxZ),null,partId(),false)
            .requested(requestedFloor,requestedCeiling);
        clipped.plotId = plotId;
        return clipped;
    }

    final ZoneBounds requested(int floor, int ceiling) {
        if (isChunkPart() || floor < MIN_BOX_Y || floor > minY || ceiling < maxY || ceiling > MAX_BOX_Y)
            throw new IllegalArgumentException("无效的原始选区高度");
        requestedFloor = floor;
        requestedCeiling = ceiling;
        return this;
    }

    /** Validate the local world without clipping columns owned by a taller peer. */
    public boolean fitsHeight(int floor, int ceiling, boolean owner) {
        if (owner && !generated().isEmpty() && (floor > generated().minY() || ceiling < generated().maxY())) return false;
        for (var part : terrain().parts()) {
            if (part.isChunkPart() && !owner) continue;
            if (part.minY < floor || part.maxY > ceiling) return false;
        }
        for (var key : cells().sections()) if (key.y()*16 < floor || key.y()*16+16 > ceiling) return false;
        return true;
    }

    /** The two selected blocks are both included. */
    public static ZoneBounds blockBox(int x1, int y1, int z1, int x2, int y2, int z2) {
        return boxFromFaces(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
            (long) Math.max(x1, x2) + 1, (long) Math.max(y1, y2) + 1, (long) Math.max(z1, z2) + 1);
    }

    private static ZoneBounds boxFromFaces(int minX, int minY, int minZ, long maxX, long maxY, long maxZ) {
        long width = maxX - minX, height = maxY - minY, depth = maxZ - minZ;
        int horizontalLimit = ChunkKey.LIMIT * 16;
        if (width < 1 || height < 1 || depth < 1) throw new IllegalArgumentException("选区每轴至少 1 格");
        if (minX < -horizontalLimit || maxX > horizontalLimit || minZ < -horizontalLimit || maxZ > horizontalLimit)
            throw new SelectionError("horizontal_limit", "选区超出世界水平坐标范围");
        if (minY < MIN_BOX_Y || maxY > MAX_BOX_Y)
            throw new IllegalArgumentException("选区 Y 须在 [" + MIN_BOX_Y + ", " + MAX_BOX_Y + ") 内");
        int west = Math.floorDiv(minX, 16), east = Math.floorDiv((int) (maxX - 1), 16) + 1;
        int north = Math.floorDiv(minZ, 16), south = Math.floorDiv((int) (maxZ - 1), 16) + 1;
        if ((long) (east - west) * (south - north) > MAX_COLUMNS)
            throw new SelectionError("column_limit", "选区最多覆盖 %s 个区块列", MAX_COLUMNS);
        if (width * height * depth > MAX_BOX_BLOCKS)
            throw new SelectionError("volume_limit", "选区体积不得超过 %s 格", MAX_BOX_BLOCKS);
        return new BlockBox(rectangle(west, east, north, south), minY, (int) maxY,
            new HorizontalBox(minX, (int) maxX, minZ, (int) maxZ));
    }

    private static List<ChunkKey> rectangle(int west, int east, int north, int south) {
        long width = (long) east - west, height = (long) south - north;
        if (width < 1 || height < 1 || width > MAX_COLUMNS || height > MAX_COLUMNS || width * height > MAX_COLUMNS)
            throw new IllegalArgumentException("Invalid zone rectangle");
        List<ChunkKey> result = new ArrayList<>();
        for (int x = west; x < east; x++) for (int z = north; z < south; z++) result.add(new ChunkKey(x, z));
        return result;
    }

    public Set<ChunkKey> columns() { return columns; }
    public Set<ChunkKey> carrierColumns() { return columns; }

    public static final class Edge {
        public final ChunkKey column;
        public final int x0, z0, x1, z1;
        private Edge(ChunkKey column, int x0, int z0, int x1, int z1) {
            this.column = column;
            this.x0 = x0;
            this.z0 = z0;
            this.x1 = x1;
            this.z1 = z1;
        }
    }

    public List<Edge> perimeter() { return edges; }

    private List<Edge> buildPerimeter() {
        List<Edge> result = new ArrayList<>();
        for (ChunkKey c : columns) {
            int x = c.x * 16, z = c.z * 16;
            if (!ownsColumn(c.x - 1, c.z)) result.add(new Edge(c, x, z, x, z + 16));
            if (!ownsColumn(c.x + 1, c.z)) result.add(new Edge(c, x + 16, z, x + 16, z + 16));
            if (!ownsColumn(c.x, c.z - 1)) result.add(new Edge(c, x, z, x + 16, z));
            if (!ownsColumn(c.x, c.z + 1)) result.add(new Edge(c, x, z + 16, x + 16, z + 16));
        }
        return result;
    }

    private List<Edge> buildBoxPerimeter() {
        List<Edge> result = new ArrayList<>();
        for (ChunkKey c : columns) {
            int west = Math.max(minX, c.x * 16), east = Math.min(maxX, (c.x + 1) * 16);
            int north = Math.max(minZ, c.z * 16), south = Math.min(maxZ, (c.z + 1) * 16);
            if (west == minX) result.add(new Edge(c, west, north, west, south));
            if (east == maxX) result.add(new Edge(c, east, north, east, south));
            if (north == minZ) result.add(new Edge(c, west, north, east, north));
            if (south == maxZ) result.add(new Edge(c, west, south, east, south));
        }
        return result;
    }

    /** Works inside a zone, outside it, and in holes in a nonrectangular zone. */
    public double distanceToBoundary(double x, double z) {
        if (!generated().isEmpty()) {
            if (terrain() != this) return terrain().distanceToBoundary(x,z);
            double best = columnDistance(x,z);
            for (var box : parts()) if (!box.isChunkPart()) best = Math.min(best,box.distanceToBoundary(x,z));
            return best;
        }
        double best = Double.POSITIVE_INFINITY;
        for (Edge edge : edges) {
            double dx = x - Math.max(edge.x0, Math.min(x, edge.x1));
            double dz = z - Math.max(edge.z0, Math.min(z, edge.z1));
            best = Math.min(best, dx * dx + dz * dz);
        }
        return Math.sqrt(best);
    }

    private double columnDistance(double x, double z) {
        var merged = boundaryColumns;
        if (merged == null) {
            var extra = new ArrayList<ChunkKey>();
            for (var part : parts()) if (part.isChunkPart()) extra.addAll(part.columns());
            boundaryColumns = merged = extra.isEmpty() ? generated() : generated().add(extra);
        }
        return merged.distance(x,z);
    }

    /** Pickup is a block-owner operation. A remote drop can be deep inside a
     * reserved factory or at a single placement without any player boundary. */
    public final boolean nearDrops(boolean guest,double x,double y,double z) {
        if (!isBlockBox()) return distanceToBoundary(x,z) <= 3;
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || y < MIN_BOX_Y-3 || y >= MAX_BOX_Y+3 || Math.abs(x) > ChunkKey.LIMIT*16.0
                || Math.abs(z) > ChunkKey.LIMIT*16.0) return false;
        return spatial().nearby(guest,(int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z),3);
    }

    /** Distance to the visible region surface, including the caps of each individual box. */
    public double distanceToBoundary(double x, double y, double z) {
        if (!isBlockBox()) return distanceToBoundary(x, z);
        if (terrain() != this) return terrain().distanceToBoundary(x,y,z);
        double best = Double.POSITIVE_INFINITY;
        if (!generated().isEmpty()) {
            double distance = columnDistance(x,z);
            best = distance*distance;
        }
        for (var box : renderParts()) {
            if (box.isChunkPart() && !generated().isEmpty()) continue;
            double dx = Math.max(box.minX - x, x - box.maxX);
            double dy = box.isChunkPart() ? Double.NEGATIVE_INFINITY : Math.max(box.minY - y, y - box.maxY);
            double dz = Math.max(box.minZ - z, z - box.maxZ);
            double outside = Math.max(dx, Math.max(dy, dz));
            if (outside <= 0) return -outside;
            dx = Math.max(0, dx);
            dy = Math.max(0, dy);
            dz = Math.max(0, dz);
            best = Math.min(best, dx * dx + dy * dy + dz * dz);
        }
        return Math.sqrt(best);
    }

    public boolean corner(int blockX, int blockZ) {
        int x = blockX / 16, z = blockZ / 16;
        boolean nw = ownsColumn(x - 1, z - 1), ne = ownsColumn(x, z - 1);
        boolean sw = ownsColumn(x - 1, z), se = ownsColumn(x, z);
        int count = (nw ? 1 : 0) + (ne ? 1 : 0) + (sw ? 1 : 0) + (se ? 1 : 0);
        return count == 1 || count == 3 || count == 2 && nw == se;
    }

    public Set<ChunkKey> rim() {
        Set<ChunkKey> result = new LinkedHashSet<>();
        for (ChunkKey column : columns) {
            for (int x = column.x - 1; x <= column.x + 1; x++) for (int z = column.z - 1; z <= column.z + 1; z++)
                if (x >= -ChunkKey.LIMIT && x < ChunkKey.LIMIT && z >= -ChunkKey.LIMIT && z < ChunkKey.LIMIT)
                    result.add(new ChunkKey(x, z));
        }
        result.removeAll(columns);
        return result;
    }

    public JsonArray jsonColumns() {
        JsonArray result = new JsonArray();
        for (ChunkKey column : columns) {
            JsonArray pair = new JsonArray();
            pair.add(new JsonPrimitive(column.x));
            pair.add(new JsonPrimitive(column.z));
            result.add(pair);
        }
        return result;
    }

    public static ZoneBounds read(JsonArray encoded, int minY, int maxY) {
        List<ChunkKey> columns = new ArrayList<>();
        for (JsonElement element : encoded) {
            JsonArray pair = element.getAsJsonArray();
            if (pair.size() != 2) throw new IllegalArgumentException("Invalid zone column");
            columns.add(new ChunkKey(pair.get(0).getAsBigDecimal().intValueExact(), pair.get(1).getAsBigDecimal().intValueExact()));
        }
        return new ZoneBounds(columns, minY, maxY);
    }

    public static ZoneBounds registered(JsonObject zone) {
        var height = GameVersion.height(zone.get("targetVersion").getAsString());
        return registered(zone, height.minY(), height.maxY());
    }

    public static ZoneBounds registered(JsonObject zone, int minY, int maxY) {
        if (zone.has("columns")) return read(zone.getAsJsonArray("columns"), minY, maxY);
        return new ZoneBounds(zone.get("minChunkX").getAsInt(), zone.get("maxChunkX").getAsInt(),
            zone.get("minChunkZ").getAsInt(), zone.get("maxChunkZ").getAsInt(), minY, maxY);
    }

    public JsonObject writeGeometry() {
        if (!cells().isEmpty()) {
            var geometry = terrain().writeGeometry();
            geometry.addProperty("singleBlocks", cells().encode());
            if (!retained().isEmpty()) geometry.addProperty("retained", retained().encode());
            return geometry;
        }
        if (!generated().isEmpty()) {
            var geometry = manual().writeGeometry();
            geometry.addProperty("generated",generated().encode());
            return geometry;
        }
        var encoded = new JsonObject();
        if (empty()) encoded.addProperty("empty", true);
        encoded.addProperty("kind", kind().name());
        encoded.addProperty("minY", minY);
        encoded.addProperty("maxY", maxY);
        if (parts().size() > 1) {
            var entries = new JsonArray();
            for (var part : parts()) entries.add(part.writeGeometry());
            encoded.add("parts", entries);
        } else if (isBlockBox()) {
            if (partId() != null) encoded.addProperty("partId", partId().toString());
            if (isChunkPart()) encoded.addProperty("wholeColumn", true);
            if (takesMaterials()) encoded.addProperty("workArea","materials");
            else if (isWorkArea()) encoded.addProperty("workArea",true);
            if (plotId != null) encoded.addProperty("plotId",plotId.toString());
            if (requestedFloor != minY || requestedCeiling != maxY) {
                encoded.addProperty("requestedFloor",requestedFloor);
                encoded.addProperty("requestedCeiling",requestedCeiling);
            }
            encoded.addProperty("minX", minX);
            encoded.addProperty("maxX", maxX);
            encoded.addProperty("minZ", minZ);
            encoded.addProperty("maxZ", maxZ);
        } else encoded.add("columns", jsonColumns());
        return encoded;
    }

    public static ZoneBounds readGeometry(JsonObject geometry) {
        var kind = geometry.get("kind");
        if (kind == null || !kind.isJsonPrimitive() || !kind.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("无效时区几何类型");
        if (geometry.has("plotId") && (!Kind.BLOCK_BOX.name().equals(kind.getAsString())
                || geometry.has("parts") || geometry.has("empty") || geometry.has("wholeColumn")))
            throw new IllegalArgumentException("子世界标识只能绑定有限选区");
        return switch (Kind.valueOf(kind.getAsString())) {
            case COLUMNS -> {
                if (geometry.has("generated")) throw new IllegalArgumentException("旧式时区不支持生成列");
                yield read(geometry.getAsJsonArray("columns"), coordinate(geometry, "minY"), coordinate(geometry, "maxY"));
            }
            case BLOCK_BOX -> {
                boolean materials = new JsonPrimitive("materials").equals(geometry.get("workArea"));
                if (geometry.has("workArea") && ((!materials && !new JsonPrimitive(true).equals(geometry.get("workArea")))
                    || geometry.has("parts") || geometry.has("wholeColumn") || geometry.has("empty")
                    || geometry.has("requestedFloor") || geometry.has("requestedCeiling")))
                    throw new IllegalArgumentException("无效工作范围");
                if (geometry.has("chunk")) throw new IllegalArgumentException("旧式区块选区不支持整列归属，请在原版模组中先释放");
                if (geometry.has("singleBlocks")) {
                    var base = geometry.deepCopy();
                    var cells = ZoneCells.decode(base.remove("singleBlocks").getAsString());
                    var retained = base.has("retained") ? ZoneCells.decode(base.remove("retained").getAsString()) : ZoneCells.EMPTY;
                    yield readGeometry(base).withCells(cells, retained);
                }
                if (geometry.has("retained")) throw new IllegalArgumentException("缺少保留方块的原生归属");
                if (geometry.has("generated")) {
                    var base = geometry.deepCopy();
                    var data = base.remove("generated");
                    if (!data.isJsonPrimitive() || !data.getAsJsonPrimitive().isString() || data.getAsString().isEmpty())
                        throw new IllegalArgumentException("无效生成列记录");
                    yield readGeometry(base).withGenerated(GeneratedColumns.decode(data.getAsString()));
                }
                if (geometry.has("parts")) {
                    if (geometry.has("empty") || geometry.has("wholeColumn")) throw new IllegalArgumentException("无效的组合时区");
                    var entries = geometry.getAsJsonArray("parts");
                    if (entries.size() > MAX_COLUMNS) throw new IllegalArgumentException("时区数量超限");
                    var parts = new ArrayList<ZoneBounds>();
                    for (var entry : entries) {
                        if (!entry.isJsonObject() || entry.getAsJsonObject().has("parts") || entry.getAsJsonObject().has("singleBlocks")
                                || entry.getAsJsonObject().has("generated")) throw new IllegalArgumentException("无效的嵌套时区");
                        parts.add(readGeometry(entry.getAsJsonObject()));
                    }
                    yield union(parts);
                }
                var b = boxFromFaces(coordinate(geometry, "minX"), coordinate(geometry, "minY"), coordinate(geometry, "minZ"),
                    coordinate(geometry, "maxX"), coordinate(geometry, "maxY"), coordinate(geometry, "maxZ"));
                if (geometry.has("empty")) {
                    if (!geometry.get("empty").getAsBoolean() || geometry.has("partId") || geometry.has("wholeColumn")
                        || b.maxX - b.minX != 1 || b.maxY - b.minY != 1 || b.maxZ - b.minZ != 1)
                        throw new IllegalArgumentException("空时区锚点无效");
                    yield emptyBox(b.minX, b.minY, b.minZ);
                }
                var id = geometry.has("partId") ? UUID.fromString(geometry.get("partId").getAsString()) : null;
                if (geometry.has("wholeColumn")) {
                    if (!new JsonPrimitive(true).equals(geometry.get("wholeColumn")) || b.columns().size() != 1
                            || b.maxX - b.minX != 16 || b.maxZ - b.minZ != 16)
                        throw new IllegalArgumentException("无效的整列时区");
                    yield fullColumn(b.columns().iterator().next(), b.minY, b.maxY, id);
                }
                var part = id == null ? b : b.identified(id, false);
                if (geometry.has("plotId")) part = part.onPlot(UUID.fromString(geometry.get("plotId").getAsString()));
                if (geometry.has("requestedFloor") || geometry.has("requestedCeiling"))
                    part.requested(coordinate(geometry,"requestedFloor"),coordinate(geometry,"requestedCeiling"));
                yield geometry.has("workArea") ? part.asWorkArea(materials ? WorkMode.MATERIALS : WorkMode.AIR_ONLY) : part;
            }
        };
    }

    private static int coordinate(JsonObject encoded, String name) {
        var value = encoded.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("无效时区坐标 " + name);
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("无效时区坐标 " + name, invalid);
        }
    }

    public double minX() { return minX; }
    public double maxX() { return maxX; }
    public double minZ() { return minZ; }
    public double maxZ() { return maxZ; }

    public boolean owns(double x, double z) {
        return x >= minX() && x < maxX() && z >= minZ() && z < maxZ() && ownsColumn(chunk(x), chunk(z));
    }

    public boolean ownsColumn(int x, int z) {
        if (x < minChunkX || x >= maxChunkX || z < minChunkZ || z >= maxChunkZ) return false;
        return columnLookup[columnSlot(x, z)] != 0;
    }

    // Chunk coordinates fit in 22 bits per axis. The sign bit tags a full-column claim.
    private int columnSlot(int x, int z) {
        long key = columnKey(x, z);
        int index = columnIndex(x, z);
        while (columnLookup[index] != 0 && (columnLookup[index] & Long.MAX_VALUE) != key)
            index = (index + 1) & (columnLookup.length - 1);
        return index;
    }

    private int columnIndex(int x, int z) {
        int hash = 31 * x + z;
        return (hash ^ (hash >>> 16)) & (columnLookup.length - 1);
    }

    private static long columnKey(int x, int z) {
        return ((long) (x + ChunkKey.LIMIT) << 32) | (z + ChunkKey.LIMIT + 1L);
    }

    public boolean ownsBlock(int x, int y, int z) {
        return ownsColumn(Math.floorDiv(x, 16), Math.floorDiv(z, 16)) && loadsHeight(y);
    }

    public boolean contains(double x, double y, double z) {
        return owns(x, z) && loadsHeight(y);
    }

    /** Native lighting crosses column faces and corners, including empty sections. */
    public final boolean crossesLightBoundary(int cx,int cz) {
        var center=classifyColumn(cx,cz);
        if (center==RegionRelation.MIXED) return true;
        for (int x=cx-1;x<=cx+1;x++) for (int z=cz-1;z<=cz+1;z++)
            if (classifyColumn(x,z)!=center) return true;
        return false;
    }

    /** True whenever this column or any of its 8 neighbors contains foreign ownership. */
    public final boolean hasForeignLightColumn(boolean special, int cx, int cz) {
        var localOnly = special ? RegionRelation.INSIDE : RegionRelation.OUTSIDE;
        for (int x = cx - 1; x <= cx + 1; x++) for (int z = cz - 1; z <= cz + 1; z++)
            if (classifyColumn(x, z) != localOnly) return true;
        return false;
    }

    public RegionRelation classifyColumn(int cx, int cz) {
        return ownsColumn(cx, cz) ? RegionRelation.INSIDE : RegionRelation.OUTSIDE;
    }

    public RegionRelation classifySection(int cx, int sectionY, int cz) {
        long y = 16L * sectionY;
        if (!ownsColumn(cx, cz) || y >= maxY || y + 16 <= minY) return RegionRelation.OUTSIDE;
        return y >= minY && y + 16 <= maxY ? RegionRelation.INSIDE : RegionRelation.MIXED;
    }

    /** Liquid corner heights, cover and flow also read across edges and corners of the cell. */
    public final boolean crossesMeshBoundary(int x, int y, int z) {
        // Generated columns are not included in the manual selection's X/Z envelope.
        if (empty() || y < minY - 1 || y > maxY) return false;
        if (generated().isEmpty() && (x < minX - 1 || x > maxX || z < minZ - 1 || z > maxZ)) return false;
        var relation = classifySection(x >> 4, y >> 4, z >> 4);
        if (relation != RegionRelation.MIXED) {
            boolean uniform = true;
            for (int sy=(y-1)>>4; sy<=(y+1)>>4; sy++) for (int sz=(z-1)>>4; sz<=(z+1)>>4; sz++)
                for (int sx=(x-1)>>4; sx<=(x+1)>>4; sx++) {
                    if (sx == (x>>4) && sy == (y>>4) && sz == (z>>4)) continue;
                    var other = classifySection(sx,sy,sz);
                    if (other == RegionRelation.MIXED) uniform = false;
                    else if (other != relation) return true;
                }
            if (uniform) return false;
        }
        boolean inside = ownsBlock(x,y,z);
        for (int dy=-1; dy<=1; dy++) for (int dz=-1; dz<=1; dz++) for (int dx=-1; dx<=1; dx++)
            if (ownsBlock(x+dx,y+dy,z+dz) != inside) return true;
        return false;
    }

    /** Includes the innermost and outermost face-neighbor cells, excluding exterior edge-only contacts. */
    public boolean isBoundaryBlock(int x, int y, int z) {
        boolean inside = ownsBlock(x, y, z);
        return inside != contains(x - 1.0, y, z) || inside != contains(x + 1.0, y, z)
            || inside != contains(x, y - 1.0, z) || inside != contains(x, y + 1.0, z)
            || inside != contains(x, y, z - 1.0) || inside != contains(x, y, z + 1.0);
    }

    public boolean loadsHeight(double y) { return y >= minY && y < maxY; }

    /** Clamps in column units so a later block-to-column division cannot underflow at zero. */
    public double interiorX(double x) { return Math.max(minX(), Math.min(x, Math.nextDown(maxX / 16.0) * 16)); }
    public double interiorZ(double z) { return Math.max(minZ(), Math.min(z, Math.nextDown(maxZ / 16.0) * 16)); }

    ZoneMotionSignal playerSweep(UUID crossing, UUID player, String scope, long epoch, long input,
                                 ZoneMotionSignal.Point from, ZoneMotionSignal.Point through) {
        return ZoneMotionSignal.sweepColumns(crossing, player, scope, epoch, input, this, from, through);
    }

    private static final class BlockBox extends ZoneBounds {
        private final List<ZoneBounds> parts;
        private final UUID id;
        private final boolean chunk;
        private final boolean hasColumns, columnsOnly;
        private volatile List<ZoneBounds> renderParts, exactParts;
        private final ZoneBounds terrain;
        private final ZoneBounds manual;
        private final GeneratedColumns generated;
        private final ZoneCells cells, retained;
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box) {
            this(columns, minY, maxY, box, null, null, false);
        }
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box, List<ZoneBounds> parts, UUID id, boolean chunk) {
            this(columns, minY, maxY, box, parts, id, chunk, null, ZoneCells.EMPTY, ZoneCells.EMPTY);
        }
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box, List<ZoneBounds> parts,
                         UUID id, boolean chunk, ZoneBounds terrain, ZoneCells cells, ZoneCells retained) {
            this(columns,minY,maxY,box,parts,id,chunk,terrain,cells,retained,
                terrain == null ? null : terrain.manual(),terrain == null ? GeneratedColumns.EMPTY : terrain.generated());
        }
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box, List<ZoneBounds> parts,
                         UUID id, boolean chunk, ZoneBounds terrain, ZoneCells cells, ZoneCells retained,
                         ZoneBounds manual, GeneratedColumns generated) {
            super(columns, minY, maxY, box);
            this.manual = manual;
            this.generated = generated;
            this.terrain = terrain;
            this.cells = cells;
            this.retained = retained;
            this.parts = parts == null ? List.of(this) : parts;
            this.id = id;
            this.chunk = chunk;
            int whole = 0;
            for (var part : this.parts) if (part.isChunkPart()) {
                for (var key : part.columns())
                    super.columnLookup[super.columnSlot(key.x, key.z)] |= Long.MIN_VALUE;
                whole++;
            }
            hasColumns = whole > 0 || !generated.isEmpty();
            columnsOnly = hasColumns && whole == this.parts.size();
        }

        @Override public ZoneBounds terrain() { return terrain == null ? this : terrain; }
        @Override public ZoneBounds manual() { return manual == null ? this : manual; }
        @Override public GeneratedColumns generated() { return generated; }
        @Override public ZoneCells cells() { return cells; }
        @Override public ZoneCells retained() { return retained; }
        @Override public boolean empty() { return !hasColumns && (terrain == null ? parts.isEmpty() : spatial().sections().isEmpty()); }
        @Override public List<ZoneBounds> parts() {
            if (terrain == null) return parts;
            var cached = exactParts;
            if (cached == null) exactParts = cached = spatial().cuboids(this);
            return cached;
        }
        @Override public Set<ChunkKey> columns() { return empty() ? Set.of() : super.columns(); }
        @Override public Set<ChunkKey> carrierColumns() { return columns(); }
        @Override public boolean ownsColumn(int x, int z) { return generated.contains(x,z) || !empty() && super.ownsColumn(x, z); }
        @Override public UUID partId() { return id; }
        @Override public boolean isChunkPart() { return chunk; }
        @Override public boolean hasWholeColumns() { return hasColumns; }
        @Override public List<ZoneBounds> renderParts() {
            var geometry = parts();
            if (!hasColumns || geometry.size() <= 1) return geometry;
            var cached = renderParts;
            if (cached == null) renderParts = cached = compactColumns(geometry);
            return cached;
        }
        @Override public Kind kind() { return Kind.BLOCK_BOX; }
        @Override public boolean isBlockBox() { return true; }
        @Override public boolean owns(double x, double z) {
            if (!generated.isEmpty()) {
                if (!Double.isFinite(x) || !Double.isFinite(z)) return false;
                if (generated.contains(chunk(x),chunk(z))) return true;
                if (terrain == null) return manual.owns(x,z);
            }
            if (terrain != null) {
                if (!(x >= minX && x < maxX && z >= minZ && z < maxZ)) return false;
                if (hasColumns && wholeColumnAt(chunk(x), chunk(z))) return true;
                return spatial().ownsHorizontal((int)Math.floor(x), (int)Math.floor(z));
            }
            if (parts.size() == 1) return x >= minX && x < maxX && z >= minZ && z < maxZ;
            if (columnsOnly) return super.owns(x, z);
            for (int i = 0; i < parts.size(); i++) if (parts.get(i).owns(x, z)) return true;
            return false;
        }
        @Override public boolean contains(double x, double y, double z) {
            if (terrain != null) {
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return false;
                return ownsBlock((int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z));
            }
            if (!generated.isEmpty()) return Double.isFinite(x) && Double.isFinite(z)
                && (generated.contains(chunk(x),chunk(z)) || manual.contains(x,y,z));
            if (columnsOnly) return owns(x, z);
            if (parts.size() == 1) return loadsHeight(y) && owns(x, z);
            if (!(x >= minX && x < maxX && z >= minZ && z < maxZ)) return false;
            if (hasColumns && wholeColumnAt(chunk(x), chunk(z))) return true;
            return loadsHeight(y)
                && spatial().owns((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        }
        @Override public boolean ownsBlock(int x, int y, int z) {
            if (terrain != null) {
                if (hasColumns && wholeAt(x,z)) return y < MIN_BOX_Y || y >= MAX_BOX_Y
                    || solidColumnAt(x >> 4,z >> 4) || !cells.contains(ZoneCells.pack(x,y,z));
                return spatial().owns(x,y,z);
            }
            if (!generated.isEmpty()) return generated.contains(x>>4,z>>4) || !manual.empty() && manual.ownsBlock(x,y,z);
            if (columnsOnly) return super.ownsColumn(x >> 4, z >> 4);
            if (hasColumns && wholeAt(x, z)) return true;
            return parts.size() == 1 ? contains(x, y, z) : spatial().owns(x, y, z);
        }
        @Override public boolean corner(int x, int z) { return (x == minX || x == maxX) && (z == minZ || z == maxZ); }

        @Override public RegionRelation classifyColumn(int cx, int cz) {
            if (!generated.isEmpty() && terrain == null)
                return generated.contains(cx,cz) ? RegionRelation.INSIDE : manual.classifyColumn(cx,cz);
            if (terrain == null && columnsOnly) return super.classifyColumn(cx, cz);
            if (hasColumns && wholeColumnAt(cx, cz)) return solidColumnAt(cx,cz) ? RegionRelation.INSIDE : RegionRelation.MIXED;
            if (terrain == null && parts.size() == 1) return relation(cx, MIN_BOX_Y, MAX_BOX_Y, cz);
            int volume = spatial().volume(cx, cz);
            return volume == 0 ? RegionRelation.OUTSIDE
                : volume == 256 * (MAX_BOX_Y - MIN_BOX_Y) ? RegionRelation.INSIDE : RegionRelation.MIXED;
        }
        @Override public RegionRelation classifySection(int cx, int sectionY, int cz) {
            if (!generated.isEmpty() && terrain == null)
                return generated.contains(cx,cz) ? RegionRelation.INSIDE : manual.classifySection(cx,sectionY,cz);
            if (columnsOnly && terrain == null) return super.classifyColumn(cx, cz);
            if (hasColumns && wholeColumnAt(cx, cz)) {
                if (solidColumnAt(cx,cz)) return RegionRelation.INSIDE;
                int n = cells.page(new ZoneSpatialIndex.Section(cx,sectionY,cz)).count(1);
                return n == 0 ? RegionRelation.INSIDE : n == ZoneSpatialIndex.CELLS ? RegionRelation.OUTSIDE : RegionRelation.MIXED;
            }
            if (terrain == null && parts.size() == 1) return relation(cx, 16L * sectionY, 16L * sectionY + 16, cz);
            var slice = spatial().slice(cx, sectionY, cz);
            return slice == null ? RegionRelation.OUTSIDE : slice.relation();
        }

        private RegionRelation relation(int cx, long low, long high, int cz) {
            long x = 16L * cx, z = 16L * cz;
            long volume = 0;
            for (var b : parts) {
                long dx = Math.min(x + 16, b.maxX) - Math.max(x, b.minX);
                long dz = Math.min(z + 16, b.maxZ) - Math.max(z, b.minZ);
                long dy = Math.min(high, b.maxY) - Math.max(low, b.minY);
                if (dx > 0 && dy > 0 && dz > 0) volume += dx * dy * dz;
            }
            return volume == 0 ? RegionRelation.OUTSIDE : volume == 256 * (high - low) ? RegionRelation.INSIDE : RegionRelation.MIXED;
        }

        @Override ZoneMotionSignal playerSweep(UUID crossing, UUID player, String scope, long epoch, long input,
                                               ZoneMotionSignal.Point from, ZoneMotionSignal.Point through) {
            var space = playerSpace();
            return space.empty() ? null : ZoneMotionSignal.sweepBox(crossing, player, scope, epoch, input, space, from, through);
        }
    }

    /** Greedy disjoint rectangles on the X/Z grid. Never bridge a gap or an explicit box. */
    private static List<ZoneBounds> compactColumns(List<ZoneBounds> source) {
        var result = new ArrayList<ZoneBounds>();
        var pending = new java.util.TreeMap<ChunkKey, ZoneBounds>(
            java.util.Comparator.comparingInt((ChunkKey k) -> k.z).thenComparingInt(k -> k.x));
        for (var part : source) {
            if (part.isChunkPart()) pending.put(part.columns().iterator().next(), part);
            else result.add(part);
        }
        while (!pending.isEmpty()) {
            var part = pending.firstEntry().getValue();
            int west = part.minChunkX, north = part.minChunkZ, east = west + 1, south = north + 1;
            while (east < ChunkKey.LIMIT && sameHeight(part, pending.get(new ChunkKey(east, north)))) east++;
            rows: while (south < ChunkKey.LIMIT) {
                for (int x = west; x < east; x++) if (!sameHeight(part, pending.get(new ChunkKey(x, south)))) break rows;
                south++;
            }
            var keys = rectangle(west, east, north, south);
            for (var key : keys) pending.remove(key);
            result.add(keys.size() == 1 ? part : new BlockBox(keys, part.minY, part.maxY,
                new HorizontalBox(west * 16, east * 16, north * 16, south * 16), null, null, true));
        }
        return List.copyOf(result);
    }

    private static boolean sameHeight(ZoneBounds a, ZoneBounds b) {
        return b != null && a.minY == b.minY && a.maxY == b.maxY;
    }

    public static int chunk(double coordinate) {
        double column = Math.floor(coordinate / 16.0);
        if (!Double.isFinite(column) || column < Integer.MIN_VALUE || column > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid world coordinate");
        return (int) column;
    }
}
