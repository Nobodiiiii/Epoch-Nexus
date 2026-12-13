package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.nobodiiiii.nexus.bridge.ChunkKey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 区块列时区保留整列写权，方块盒在三个轴上均使用半开区间。 */
public sealed class ZoneBounds {
    public static final int MAX_COLUMNS = 64;
    public static final int MAX_BOX_BLOCKS = 1_048_576;
    public static final int MIN_BOX_Y = -64, MAX_BOX_Y = 320;
    public enum Kind { COLUMNS, BLOCK_BOX }
    public enum RegionRelation { OUTSIDE, INSIDE, MIXED }

    public final int minChunkX, maxChunkX, minChunkZ, maxChunkZ, minY, maxY;
    public final int minX, maxX, minZ, maxZ;
    private final Set<ChunkKey> columns;
    private final long[] columnLookup;
    private final List<Edge> edges;

    public ZoneBounds(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, int minY, int maxY) {
        this(rectangle(minChunkX, maxChunkX, minChunkZ, maxChunkZ), minY, maxY);
    }

    public ZoneBounds(Collection<ChunkKey> columns, int minY, int maxY) {
        this(columns, minY, maxY, null);
    }

    private record HorizontalBox(int minX, int maxX, int minZ, int maxZ) {}

    private ZoneBounds(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box) {
        if (columns.isEmpty() || columns.size() > MAX_COLUMNS || minY >= maxY)
            throw new IllegalArgumentException("时区列数须为 1 至 " + MAX_COLUMNS + "，且高度范围必须有效");
        this.columns = Collections.unmodifiableSet(new LinkedHashSet<>(columns));
        // Allocate once per shape. Runtime membership uses primitive keys, including sparse column shapes.
        columnLookup = new long[Integer.highestOneBit(this.columns.size()) * 4];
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
        edges = List.copyOf(box == null ? buildPerimeter() : buildBoxPerimeter());
    }

    public Kind kind() { return Kind.COLUMNS; }
    public boolean isBlockBox() { return false; }
    public List<ZoneBounds> parts() { return List.of(); }
    public UUID partId() { return null; }
    public boolean isChunkPart() { return false; }

    public ZoneBounds identified(UUID id, boolean chunk) {
        if (!isBlockBox() || parts().size() != 1 || id == null || chunk &&
            (columns.size() != 1 || maxX - minX != 16 || maxZ - minZ != 16))
            throw new IllegalArgumentException("无效的时区范围");
        return new BlockBox(columns, minY, maxY, new HorizontalBox(minX, maxX, minZ, maxZ), null, id, chunk);
    }

    /** Parts retain their individual faces and identities, including adjacent chunks. */
    public static ZoneBounds union(List<ZoneBounds> parts) {
        if (parts.isEmpty() || parts.size() > MAX_COLUMNS) throw new IllegalArgumentException("时区数量须为 1 至 " + MAX_COLUMNS);
        var columns = new LinkedHashSet<ChunkKey>();
        var ids = new LinkedHashSet<UUID>();
        int x = Integer.MAX_VALUE, y = x, z = x, endX = Integer.MIN_VALUE, endY = endX, endZ = endX;
        for (int i = 0; i < parts.size(); i++) {
            var b = parts.get(i);
            if (b.parts().size() != 1 || b.partId() != null && !ids.add(b.partId()))
                throw new IllegalArgumentException("无效或重复的时区");
            for (int j = 0; j < i; j++)
                if (!ZoneInteractionRules.clearOfBox(parts.get(j), b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ))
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
        for (var part : parts()) if (part.contains(x, y, z)) return part;
        return null;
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
            throw new IllegalArgumentException("选区超出世界水平坐标范围");
        if (minY < MIN_BOX_Y || maxY > MAX_BOX_Y)
            throw new IllegalArgumentException("选区 Y 须在 [" + MIN_BOX_Y + ", " + MAX_BOX_Y + ") 内");
        int west = Math.floorDiv(minX, 16), east = Math.floorDiv((int) (maxX - 1), 16) + 1;
        int north = Math.floorDiv(minZ, 16), south = Math.floorDiv((int) (maxZ - 1), 16) + 1;
        if ((long) (east - west) * (south - north) > MAX_COLUMNS)
            throw new IllegalArgumentException("选区最多覆盖 " + MAX_COLUMNS + " 个区块列");
        if (width * height * depth > MAX_BOX_BLOCKS)
            throw new IllegalArgumentException("选区体积不得超过 " + MAX_BOX_BLOCKS + " 格");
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
        double best = Double.POSITIVE_INFINITY;
        for (Edge edge : edges) {
            double dx = x - Math.max(edge.x0, Math.min(x, edge.x1));
            double dz = z - Math.max(edge.z0, Math.min(z, edge.z1));
            best = Math.min(best, dx * dx + dz * dz);
        }
        return Math.sqrt(best);
    }

    /** Distance to any face a player could cross, including the caps of each individual box. */
    public double distanceToBoundary(double x, double y, double z) {
        if (!isBlockBox()) return distanceToBoundary(x, z);
        double best = Double.POSITIVE_INFINITY;
        for (var box : parts()) {
            double dx = Math.max(box.minX - x, x - box.maxX);
            double dy = Math.max(box.minY - y, y - box.maxY);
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

    public static ZoneBounds registered(JsonObject zone, int minY, int maxY) {
        if (zone.has("columns")) return read(zone.getAsJsonArray("columns"), minY, maxY);
        return new ZoneBounds(zone.get("minChunkX").getAsInt(), zone.get("maxChunkX").getAsInt(),
            zone.get("minChunkZ").getAsInt(), zone.get("maxChunkZ").getAsInt(), minY, maxY);
    }

    public JsonObject writeGeometry() {
        var encoded = new JsonObject();
        encoded.addProperty("kind", kind().name());
        encoded.addProperty("minY", minY);
        encoded.addProperty("maxY", maxY);
        if (parts().size() > 1) {
            var entries = new JsonArray();
            for (var part : parts()) entries.add(part.writeGeometry());
            encoded.add("parts", entries);
        } else if (isBlockBox()) {
            if (partId() != null) encoded.addProperty("partId", partId().toString());
            if (isChunkPart()) encoded.addProperty("chunk", true);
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
        return switch (Kind.valueOf(kind.getAsString())) {
            case COLUMNS -> read(geometry.getAsJsonArray("columns"), coordinate(geometry, "minY"), coordinate(geometry, "maxY"));
            case BLOCK_BOX -> {
                if (geometry.has("parts")) {
                    var entries = geometry.getAsJsonArray("parts");
                    if (entries.size() > MAX_COLUMNS) throw new IllegalArgumentException("时区数量超限");
                    var parts = new ArrayList<ZoneBounds>();
                    for (var entry : entries) {
                        if (!entry.isJsonObject() || entry.getAsJsonObject().has("parts")) throw new IllegalArgumentException("无效的嵌套时区");
                        parts.add(readGeometry(entry.getAsJsonObject()));
                    }
                    yield union(parts);
                }
                var b = boxFromFaces(coordinate(geometry, "minX"), coordinate(geometry, "minY"), coordinate(geometry, "minZ"),
                    coordinate(geometry, "maxX"), coordinate(geometry, "maxY"), coordinate(geometry, "maxZ"));
                yield geometry.has("partId") ? b.identified(UUID.fromString(geometry.get("partId").getAsString()),
                    geometry.has("chunk") && geometry.get("chunk").getAsBoolean()) : b;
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
        long key = columnKey(x, z);
        for (int index = columnIndex(x, z); columnLookup[index] != 0; index = (index + 1) & (columnLookup.length - 1))
            if (columnLookup[index] == key) return true;
        return false;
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

    public RegionRelation classifyColumn(int cx, int cz) {
        return ownsColumn(cx, cz) ? RegionRelation.INSIDE : RegionRelation.OUTSIDE;
    }

    public RegionRelation classifySection(int cx, int sectionY, int cz) {
        long y = 16L * sectionY;
        if (!ownsColumn(cx, cz) || y >= maxY || y + 16 <= minY) return RegionRelation.OUTSIDE;
        return y >= minY && y + 16 <= maxY ? RegionRelation.INSIDE : RegionRelation.MIXED;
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

    ZoneCameraMath.ScissorRect sceneScissor(ZoneCameraMath.CameraFramePacket frame) { return ZoneCameraMath.columnScissor(frame); }
    boolean scenePredictedOverlap(ZoneCameraMath.CameraFramePacket frame, double pad) {
        return ZoneCameraMath.columnPredictedOverlap(frame, pad);
    }
    boolean sceneVisible(ZoneCameraMath.CameraFramePacket frame, ChunkKey column, int low, int high) {
        return ZoneCameraMath.columnVisible(frame, column, low, high);
    }
    ZoneCameraMath.RayInterval sceneIntersect(ZoneCameraMath.Vec3 origin, ZoneCameraMath.Vec3 direction) {
        return ZoneCameraMath.intersectColumns(this, origin, direction);
    }

    ZoneMotionSignal playerSweep(UUID crossing, UUID player, String scope, long epoch, long input,
                                 ZoneMotionSignal.Point from, ZoneMotionSignal.Point through) {
        return ZoneMotionSignal.sweepColumns(crossing, player, scope, epoch, input, this, from, through);
    }

    private static final class BlockBox extends ZoneBounds {
        private final List<ZoneBounds> parts;
        private final UUID id;
        private final boolean chunk;
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box) {
            this(columns, minY, maxY, box, null, null, false);
        }
        private BlockBox(Collection<ChunkKey> columns, int minY, int maxY, HorizontalBox box, List<ZoneBounds> parts, UUID id, boolean chunk) {
            super(columns, minY, maxY, box);
            this.parts = parts == null ? List.of(this) : parts;
            this.id = id;
            this.chunk = chunk;
        }

        @Override public List<ZoneBounds> parts() { return parts; }
        @Override public UUID partId() { return id; }
        @Override public boolean isChunkPart() { return chunk; }
        @Override public Kind kind() { return Kind.BLOCK_BOX; }
        @Override public boolean isBlockBox() { return true; }
        @Override public boolean owns(double x, double z) {
            if (parts.size() == 1) return x >= minX && x < maxX && z >= minZ && z < maxZ;
            for (int i = 0; i < parts.size(); i++) if (parts.get(i).owns(x, z)) return true;
            return false;
        }
        @Override public boolean contains(double x, double y, double z) {
            if (parts.size() == 1) return loadsHeight(y) && owns(x, z);
            for (int i = 0; i < parts.size(); i++) if (parts.get(i).contains(x, y, z)) return true;
            return false;
        }
        @Override public boolean ownsBlock(int x, int y, int z) { return contains(x, y, z); }
        @Override public boolean corner(int x, int z) { return (x == minX || x == maxX) && (z == minZ || z == maxZ); }

        @Override public RegionRelation classifyColumn(int cx, int cz) { return relation(cx, MIN_BOX_Y, MAX_BOX_Y, cz); }
        @Override public RegionRelation classifySection(int cx, int sectionY, int cz) {
            return relation(cx, 16L * sectionY, 16L * sectionY + 16, cz);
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

        @Override ZoneCameraMath.ScissorRect sceneScissor(ZoneCameraMath.CameraFramePacket frame) {
            return ZoneCameraMath.boxScissor(frame);
        }
        @Override boolean scenePredictedOverlap(ZoneCameraMath.CameraFramePacket frame, double pad) {
            return ZoneCameraMath.boxPredictedOverlap(frame, pad);
        }
        @Override boolean sceneVisible(ZoneCameraMath.CameraFramePacket frame, ChunkKey column, int low, int high) {
            return ZoneCameraMath.boxVisible(frame, column, low, high);
        }
        @Override ZoneCameraMath.RayInterval sceneIntersect(ZoneCameraMath.Vec3 origin, ZoneCameraMath.Vec3 direction) {
            return ZoneCameraMath.intersectBox(this, origin, direction);
        }
        @Override ZoneMotionSignal playerSweep(UUID crossing, UUID player, String scope, long epoch, long input,
                                               ZoneMotionSignal.Point from, ZoneMotionSignal.Point through) {
            return ZoneMotionSignal.sweepBox(crossing, player, scope, epoch, input, this, from, through);
        }
    }

    public static int chunk(double coordinate) {
        double column = Math.floor(coordinate / 16.0);
        if (!Double.isFinite(column) || column < Integer.MIN_VALUE || column > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid world coordinate");
        return (int) column;
    }
}
