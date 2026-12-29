package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * The manifest is the only commit point. A save-time append contains the bit
 * differences since the preceding revision. Readers consume the committed
 * prefix only. Compaction writes a new file before swapping the manifest.
 */
final class OwnershipJournal {
    private static final int MAGIC = 0x4e584a01, MAX_BYTES = 8 << 20, MAX_ENTRIES = 128;
    private static final int LAYERS = 4;
    private static final byte[] START = new byte[32];
    private static final ZoneCells[] EMPTY = {ZoneCells.EMPTY, ZoneCells.EMPTY, ZoneCells.EMPTY, ZoneCells.EMPTY};

    private record Cursor(UUID id, int bytes, int entries, byte[] hash) {
        Cursor {
            if (bytes < 0 || bytes > MAX_BYTES || entries < 0 || entries > MAX_ENTRIES || hash.length != START.length)
                throw new IllegalArgumentException("归属日志位置超限");
        }
        JsonObject json() {
            return AtomicFiles.objectOf("id",id,"bytes",bytes,"entries",entries,"sha256",HexFormat.of().formatHex(hash));
        }
        static Cursor read(JsonObject obj) {
            var value = new Cursor(BoxJson.uuid(obj.get("id")),BoxJson.integer(obj.get("bytes")),
                BoxJson.integer(obj.get("entries")),HexFormat.of().parseHex(BoxJson.string(obj.get("sha256"))));
            if (value.entries == 0 || value.bytes == 0) throw new IllegalArgumentException("无效的归属日志位置");
            return value;
        }
        Path file(Path manifest) throws IOException {
            Path file = manifest.resolveSibling("ownership-" + id + ".bin");
            if (Files.isSymbolicLink(file) || !AtomicFiles.inside(file, manifest.getParent()))
                throw new IOException("无效的归属日志路径");
            return file;
        }
    }
    private record Snapshot(JsonObject root, Cursor cursor, BlockBoxManifest value) {}
    // Both the render session and the two native stores may poll the same save.
    // Hold only the latest immutable root per open world, never its history.
    private static final Map<Path, Snapshot> cache = new LinkedHashMap<>(8,.75f,true);

    private static synchronized void publish(Path path, Snapshot snapshot) {
        cache.put(path,snapshot);
        if (cache.size() > 4) cache.remove(cache.keySet().iterator().next());
    }
    private static synchronized Snapshot cached(Path path) { return cache.get(path); }
    private static ZoneCells[] layers(BlockBoxManifest m) {
        return new ZoneCells[]{m.bounds().cells(), m.bounds().retained(), m.aligned(), m.alignedRetained()};
    }
    private static byte[] digest(byte[] before, byte[] entry) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            hash.update(before);
            return hash.digest(entry);
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static byte[] encode(ZoneCells[] base, ZoneCells[] next) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            ZoneCells first = null;
            for (int i = 0; i < LAYERS; i++) {
                var diff = base[i].xorIfFits(next[i]);
                if (diff == null) return null; // Compact from the complete current layout instead.
                if (i == 0) first = diff;
                if (i == 1 && !diff.isEmpty() && diff.equals(first)) {
                    out.writeInt(-1);
                    continue;
                }
                var data = Base64.getDecoder().decode(diff.encode());
                out.writeInt(data.length);
                out.write(data);
            }
        }
        return bytes.toByteArray();
    }

    private static void apply(byte[] entry, ZoneCells[] layers) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(entry))) {
            if (in.readInt() != MAGIC) throw new IOException("归属日志版本不符");
            ZoneCells first = null;
            for (int i = 0; i < LAYERS; i++) {
                int size = in.readInt();
                ZoneCells diff;
                if (size == -1 && i == 1) diff = first;
                else {
                    if (size < 0 || size > in.available() || size > (1 << 20)) throw new IOException("归属页长度无效");
                    byte[] bytes = new byte[size];
                    in.readFully(bytes);
                    diff = ZoneCells.decode(Base64.getEncoder().encodeToString(bytes));
                }
                if (i == 0) first = diff;
                layers[i] = layers[i].xor(diff);
            }
            if (in.read() != -1) throw new IOException("归属日志尾部数据无效");
        }
    }

    static void save(Path path, BlockBoxManifest next, BlockBoxManifest expected) throws IOException {
        var old = cached(path);
        if (old != null && (expected == null || equivalent(expected,old.value) != expected)) old = null;
        var base = old == null ? null : old.cursor;
        var root = next.root(next.bounds().terrain());
        Cursor cursor = null;
        if (!next.bounds().cells().isEmpty() || !next.aligned().isEmpty()) {
            var after = layers(next);
            byte[] entry = base == null || base.entries >= MAX_ENTRIES ? null : encode(layers(expected),after);
            boolean append = entry != null && base.bytes + entry.length + 4 <= MAX_BYTES;
            var start = append ? base : new Cursor(UUID.randomUUID(),0,0,START);
            if (!append) entry = encode(EMPTY, after);
            cursor = new Cursor(start.id,start.bytes + entry.length + 4,start.entries+1,digest(start.hash,entry));
            var payload = ByteBuffer.allocate(entry.length + 4);
            payload.putInt(entry.length).put(entry).flip();
            try (var file = FileChannel.open(cursor.file(path), append
                    ? Set.of(StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)
                    : Set.of(StandardOpenOption.WRITE,StandardOpenOption.CREATE_NEW,LinkOption.NOFOLLOW_LINKS))) {
                if (file.size() < start.bytes) throw new IOException("归属日志缺少已提交数据");
                file.truncate(start.bytes);
                file.position(start.bytes);
                while (payload.hasRemaining()) file.write(payload);
            }
            root.add("ownership",cursor.json());
        }
        AtomicFiles.atomicJson(path,root);
        publish(path,new Snapshot(root,cursor,next));
        if (base != null && (cursor == null || !cursor.id.equals(base.id))) {
            // A reader racing compaction will re-read the new root.
            try { Files.deleteIfExists(base.file(path)); }
            catch (IOException busy) { /* old generation has no authority */ }
        }
    }

    static BlockBoxManifest read(Path path, UUID zone, BlockBoxManifest previous) throws IOException {
        for (int attempt=0; ; attempt++) {
            var root = AtomicFiles.readObject(path);
            // Older layouts legitimately stored cells inline. Report the actual
            // format boundary before trying to interpret any current page data.
            try { BlockBoxManifest.requireSchema(root); }
            catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage(),invalid); }
            if (!BoxJson.uuid(root.get("zoneId")).equals(zone)) throw new IOException("方块盒清单与目录 ID 不符");
            var old = previous == null ? null : cached(path);
            if (old != null && old.root.equals(root)) return equivalent(previous,old.value);
            try {
                if (root.has("ownership") && !root.get("ownership").isJsonObject()
                        || !root.has("geometry") || !root.get("geometry").isJsonObject())
                    throw new IOException("磁盘清单缺少有效几何或归属页");
                var cursor = root.has("ownership") ? Cursor.read(root.getAsJsonObject("ownership")) : null;
                var geometry = root.getAsJsonObject("geometry");
                if (geometry == null || geometry.has("singleBlocks") || root.has("aligned") || root.has("alignedRetained"))
                    throw new IOException("磁盘清单中的归属页格式无效");
                boolean reuse = old != null && old.root.get("geometry").equals(geometry);
                ZoneBounds shape = reuse ? old.value.bounds() : ZoneBounds.readGeometry(geometry);
                var masks = cursor == null ? EMPTY : replay(path,cursor,old);
                shape = shape.withCells(masks[0],masks[1]);
                var value = equivalent(previous,BlockBoxManifest.parse(root,shape,masks[2],masks[3]));
                publish(path,new Snapshot(root,cursor,value));
                return value;
            } catch (NoSuchFileException generationChanged) {
                if (attempt >= 2 || root.equals(AtomicFiles.readObject(path))) throw generationChanged;
            }
        }
    }

    static BlockBoxManifest equivalent(BlockBoxManifest previous, BlockBoxManifest value) {
        if (previous != null && previous != value && previous.layoutRevision() == value.layoutRevision()
                && previous.state() == value.state() && previous.json().equals(value.json())) return previous;
        return value;
    }

    private static ZoneCells[] replay(Path path, Cursor target, Snapshot old) throws IOException {
        boolean resume = old != null && old.cursor != null && old.cursor.id.equals(target.id)
            && old.cursor.entries < target.entries && old.cursor.bytes < target.bytes;
        var masks = resume ? layers(old.value) : EMPTY.clone();
        var start = resume ? old.cursor : new Cursor(target.id,0,0,START);
        byte[] hash = start.hash;
        try (var file = FileChannel.open(target.file(path),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            file.position(start.bytes);
            var bytes = ByteBuffer.allocate(target.bytes-start.bytes);
            while (bytes.hasRemaining()) if (file.read(bytes) < 0) throw new EOFException("归属日志不完整");
            bytes.flip();
            for (int i=start.entries; i<target.entries; i++) {
                if (bytes.remaining() < 4) throw new EOFException("缺少归属变更");
                int n = bytes.getInt();
                if (n <= 0 || n > bytes.remaining()) throw new IOException("归属变更长度无效");
                byte[] data = new byte[n];
                bytes.get(data);
                hash = digest(hash,data);
                apply(data,masks);
            }
            if (bytes.hasRemaining() || !MessageDigest.isEqual(hash,target.hash)) throw new IOException("归属日志校验失败");
        }
        return masks;
    }
    private OwnershipJournal() {}
}
