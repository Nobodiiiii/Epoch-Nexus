package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.bridge.ItemMesh.Snapshot;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static com.nobodiiiii.nexus.bridge.ItemMesh.*;

/** A mesh and its small, local sprite table become visible in a single atomic rename. */
public final class ItemModelStore {
    private static final int FORMAT = 0x4e494d01;
    static final int MAX_FILE = 512 * 1024;
    private static final int BUCKET = 1024 * 1024; // 256 buckets, independent of the icon budget.
    private final ItemIconStore paths;

    public ItemModelStore(ItemIconStore paths) { this.paths = paths; }

    public byte[] encoded(String key) throws IOException { return paths.load(VisualExchange.MODEL,key); }

    public Snapshot read(String key) throws IOException { return decode(encoded(key)); }

    public static Snapshot decode(byte[] data) throws IOException {
        if (data == null || data.length > MAX_FILE) throw new IOException("Invalid item model file");
        var inflater = new Inflater();
        try (var file = new InflaterInputStream(new ByteArrayInputStream(data),inflater);
             var in = new DataInputStream(new BufferedInputStream(file))) {
            if (in.readInt() != FORMAT) throw new IOException("Unknown item mesh format");
            int count = in.readUnsignedByte();
            if (count == 0) {
                checkEnd(in,inflater,data.length);
                return null;
            }
            int gui3d = in.readUnsignedByte();
            if (gui3d > 1) throw new IOException("Invalid item display mode");
            int size = in.readUnsignedShort();
            if (count < 1 || count > MAX_SPRITES || size < 1 || size > MAX_FACES) throw new IOException("Invalid mesh size");
            float[][] poses = new float[Context.values().length][16];
            for (float[] m : poses) for (int i=0; i<m.length; i++) m[i] = in.readFloat();
            Sprite[] sprites = new Sprite[count];
            int pixels = 0;
            for (int i=0; i<count; i++) {
                int w = in.readUnsignedByte(), h = in.readUnsignedByte();
                pixels += w*h;
                if (w == 0 || h == 0 || w > MAX_EDGE || h > MAX_EDGE || pixels > MAX_PIXELS)
                    throw new IOException("Invalid item sprite size");
                byte[] rgba = new byte[w*h*4];
                in.readFully(rgba);
                sprites[i] = new Sprite(w,h,rgba);
            }
            Face[] faces = new Face[size];
            for (int i=0; i<size; i++) {
                int sprite = in.readUnsignedByte();
                if (sprite >= count) throw new IOException("Invalid item sprite index");
                float[] points = new float[20];
                for (int k=0; k<20; k++) points[k] = in.readFloat();
                int[] colors = new int[4];
                for (int k=0; k<4; k++) colors[k] = in.readInt();
                faces[i] = new Face(sprite,points,colors);
            }
            checkEnd(in,inflater,data.length);
            return new Snapshot(new ItemMesh(gui3d == 1,poses,faces),sprites);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid item geometry",invalid);
        } finally { inflater.end(); }
    }

    private static void checkEnd(DataInputStream in, Inflater inflater, int bytes) throws IOException {
        if (in.read() != -1 || !inflater.finished() || inflater.getBytesRead() != bytes)
            throw new IOException("Invalid item mesh end");
    }

    public void write(String key, Snapshot snapshot) throws IOException {
        Path path = paths.modelFile(key,true);
        // A new resource pack may replace a formerly static model with a dynamic one.
        if (snapshot == null && !Files.exists(path,LinkOption.NOFOLLOW_LINKS)) return;
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(bytes)))) {
            out.writeInt(FORMAT);
            out.writeByte(snapshot == null ? 0 : snapshot.sprites().length);
            if (snapshot != null) {
                ItemMesh mesh = snapshot.mesh();
                out.writeBoolean(mesh.gui3d);
                out.writeShort(mesh.faces.length);
                for (Context context : Context.values()) for (float f : mesh.transform(context)) out.writeFloat(f);
                for (Sprite sprite : snapshot.sprites()) {
                    out.writeByte(sprite.width());
                    out.writeByte(sprite.height());
                    out.write(sprite.rgba());
                }
                for (Face face : mesh.faces) {
                    out.writeByte(face.sprite);
                    for (float f : face.vertices) out.writeFloat(f);
                    for (int c : face.colors) out.writeInt(c);
                }
            }
        }
        if (bytes.size() > MAX_FILE) throw new IOException("Item model too large");
        AtomicFiles.atomicBytes(path,bytes.toByteArray());
        trim(path.getParent());
    }

    private static void trim(Path directory) throws IOException {
        List<Path> files = new ArrayList<>();
        long size = 0;
        try (var entries = Files.newDirectoryStream(directory,"*.mesh")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.endsWith(".mesh") && !ItemIconStore.version(name.substring(0,name.length()-5)).isEmpty()
                        && Files.isRegularFile(entry,LinkOption.NOFOLLOW_LINKS)) {
                    size += entry.toFile().length();
                    files.add(entry);
                }
            }
        }
        if (size <= BUCKET && files.size() <= 256) return;
        files.sort(Comparator.comparingLong(p -> p.toFile().lastModified()));
        for (int i=0; i<files.size() && (size > BUCKET || files.size()-i > 256); i++) {
            Path old = files.get(i);
            size -= old.toFile().length();
            Files.deleteIfExists(old);
        }
    }
}
