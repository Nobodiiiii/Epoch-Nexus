package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Main-world storage only. An unrepresentable block in a box stays active, but a whole
 * column cannot have holes. Put those native blocks and any extra home layers aside
 * until release. The peer sees only air at omitted positions, never these bytes.
 */
public final class ColumnHome<T> {
    public interface Local<T> {
        /** Null for air. State and tile data belong to this version's registry. */
        T snapshot(long position) throws IOException;
        byte[] encode(List<T> palette) throws IOException;
        List<T> decode(byte[] palette) throws IOException;
        void replace(long position, T block) throws IOException;
    }

    private final ZoneBounds part;
    private final int floor;
    private final int[] cells;
    private final List<T> palette;
    private final Local<T> local;

    private ColumnHome(ZoneBounds part, int floor, int[] cells, List<T> palette, Local<T> local) {
        this.part = part;
        this.floor = floor;
        this.cells = cells;
        this.palette = palette;
        this.local = local;
    }

    private static Path path(BoxMigration.Side side, ZoneBounds part) throws IOException {
        if (side.special() || !part.isChunkPart() || part.partId() == null)
            throw new IOException("整列原生封存仅能由主端读写");
        var root = side.mainWorld();
        var path = side.manifest().directory(root).resolve("home").resolve(part.partId() + ".local");
        if (!AtomicFiles.inside(path, root)) throw new IOException("整列封存路径超出主世界");
        return path;
    }

    private static long position(ZoneBounds part, int floor, int i) {
        return ZoneCells.pack(part.minX + (i & 15), floor + (i >>> 8), part.minZ + ((i >>> 4) & 15));
    }

    /** Save before replacing anything. A retried seed must use the original archive. */
    public static <T> void park(BoxMigration.Side main, String version, BoxMigration.Exclusions omissions,
                                Local<T> local) throws IOException {
        main.requireThread();
        var part = main.manifest().transferBounds();
        if (!part.isChunkPart()) return;
        var file = path(main, part);
        var height = GameVersion.height(version);
        var mount=LiveMount.find(main.mainWorld(),main.manifest().zoneId());
        if (mount==null ? !Files.exists(file) : mount.local(file)==null) {
            var ids = new LinkedHashMap<T, Integer>();
            int[] cells = new int[(height.maxY() - height.minY()) * 256];
            for (int i = 0; i < cells.length; i++) {
                long pos = position(part, height.minY(), i);
                if (part.loadsHeight(ZoneCells.y(pos)) && !omissions.skips(pos)) continue;
                T state = local.snapshot(pos);
                if (state != null) cells[i] = ids.computeIfAbsent(state, ignored -> ids.size() + 1);
            }
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(bytes)))) {
                out.writeUTF(version);
                out.writeUTF(main.manifest().zoneId().toString());
                out.writeUTF(part.partId().toString());
                out.writeInt(part.minX);
                out.writeInt(part.minZ);
                for (int index : cells) out.writeInt(index);
                byte[] data = local.encode(List.copyOf(ids.keySet()));
                out.writeInt(data.length);
                out.write(data);
            }
            if (mount==null) AtomicFiles.atomicBytes(file,bytes.toByteArray());
            else mount.stage(file,bytes.toByteArray());
        }
        // Also prove the local decoder can reopen this file before changing the world.
        read(main, version, part, local).apply(false);
    }

    private static <T> ColumnHome<T> read(BoxMigration.Side main, String version, ZoneBounds part,
                                          Local<T> local) throws IOException {
        var height = GameVersion.height(version);
        var mount=LiveMount.find(main.mainWorld(),main.manifest().zoneId());
        var file=path(main,part);
        var compressed=mount==null ? Files.readAllBytes(file) : mount.local(file);
        if (compressed==null) throw new IOException("缺少原生整列封存");
        try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new ByteArrayInputStream(compressed))))) {
            if (!version.equals(in.readUTF()) || !main.manifest().zoneId().toString().equals(in.readUTF())
                    || !part.partId().toString().equals(in.readUTF()) || part.minX != in.readInt() || part.minZ != in.readInt())
                throw new IOException("本地原生封存与当前整列不符");
            int[] cells = new int[(height.maxY() - height.minY()) * 256];
            for (int i = 0; i < cells.length; i++) cells[i] = in.readInt();
            int size = in.readInt();
            if (size < 0 || size > 64 << 20) throw new IOException("原生封存长度无效");
            var bytes = new byte[size];
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException("原生封存存在多余数据");
            var entries = local.decode(bytes);
            for (int id : cells) if (id < 0 || id > entries.size()) throw new IOException("原生封存索引无效");
            return new ColumnHome<>(part, height.minY(), cells, entries, local);
        }
    }

    /** Validate every affected column before any returning terrain is installed. */
    public static <T> Map<Long, ColumnHome<T>> returning(BoxMigration.Side main, String version, Local<T> local) throws IOException {
        main.requireThread();
        Map<Long, ColumnHome<T>> result = new LinkedHashMap<>();
        for (var part : main.manifest().transferBounds().parts()) if (part.isChunkPart())
            result.put(key(part.minX, part.minZ), read(main, version, part, local));
        return result;
    }

    private static long key(int x, int z) { return ((long) (x >> 4) << 32) | ((z >> 4) & 0xffffffffL); }

    public static void checkSpace(Map<Long, ? extends ColumnHome<?>> homes, long position) throws BoxMigration.Declined {
        if (homes.isEmpty()) return;
        int x = ZoneCells.x(position), y = ZoneCells.y(position), z = ZoneCells.z(position);
        ColumnHome<?> home = homes.get(key(x,z));
        if (home != null && home.cells[((y - home.floor) << 8) | ((z & 15) << 4) | (x & 15)] != 0)
            throw new BoxMigration.Declined("此处有主端封存方块，迁回前请先清空客端位置 (" + x + ", " + y + ", " + z + ")");
    }

    public void restore() throws IOException { apply(true); }

    private void apply(boolean restore) throws IOException {
        for (int i = 0; i < cells.length; i++) if (cells[i] != 0)
            local.replace(position(part, floor, i), restore ? palette.get(cells[i] - 1) : null);
    }

    static void released(BoxMigration.Side main, ZoneBounds area) throws IOException {
        var mount=LiveMount.find(main.mainWorld(),main.manifest().zoneId());
        for (var part : area.parts()) if (part.isChunkPart()) {
            var file=path(main,part);
            if (mount==null) Files.deleteIfExists(file);
            else mount.stage(file,null);
        }
    }
}
