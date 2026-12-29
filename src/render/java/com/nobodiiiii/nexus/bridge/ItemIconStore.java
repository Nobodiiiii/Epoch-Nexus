package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Only the producing profile stores snapshots. Consumers fetch display data by key on the item I/O worker. */
public final class ItemIconStore {
    public static final String TAG = PortableItem.ICON;
    public static final int SIZE = 64, BYTES = SIZE * SIZE * 4;
    private static final int FORMAT = 0x4e494301, LABEL = 0x4e494c01;
    private final Path root;

    // The item registry can initialize before the profile. An explicit directory is a self-contained store.
    public ItemIconStore() { root = null; }
    public ItemIconStore(Path root) { this.root = root.toAbsolutePath().normalize(); }

    /** Label-only captures never allocate pixels or masquerade as an image after a restart. */
    public record Picture(String name, byte[] rgba) {
        public Picture {
            if (name.length() > 256 || rgba != null && rgba.length != BYTES) throw new IllegalArgumentException("Invalid item picture");
        }
        public static Picture label(String name) { return new Picture(name.substring(0, Math.min(256, name.length())), null); }
    }

    public static String version(String key) { return PortableItem.iconVersion(key); }

    private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile("[a-f0-9]{64}");
    public static boolean reference(String key) { return key != null && key.length()==64 && REFERENCE.matcher(key).matches(); }

    public static String key(String version, String instance, String item) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(instance.getBytes(StandardCharsets.UTF_8));
            digest.update((byte)0);
            byte[] hash = digest.digest(item.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(version).append('-');
            for (byte b : hash) result.append(Character.forDigit((b >> 4) & 15,16)).append(Character.forDigit(b & 15,16));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private Path file(String key, boolean create) throws IOException {
        return file(key, create, ".icon");
    }

    Path modelFile(String key, boolean create) throws IOException {
        return file(key, create, ".mesh");
    }

    private Path file(String key, boolean create, String extension) throws IOException {
        if (".view".equals(extension) ? !reference(key) : version(key).isEmpty()) throw new IOException("Invalid icon key");
        Path base = root;
        if (base == null) {
            if (MinecraftPaths.configuredRoot() == null) throw new IOException("Item cache profile is not initialized");
            base = MinecraftPaths.epoch().resolve("cache/item-icons");
        }
        Path directory = base.resolve(key.substring(key.length()-2));
        if (create && !AtomicFiles.resolve(directory).equals(directory)) throw new IOException("Redirected icon cache");
        if (create) Files.createDirectories(directory);
        if (!directory.toRealPath().equals(directory)) throw new IOException("Redirected icon cache");
        return directory.resolve(key + extension);
    }

    private static int limit(int kind) throws IOException {
        return switch (kind) {
            case VisualExchange.ICON -> 6 + 3 * 256 + BYTES;
            case VisualExchange.INDEX -> 80;
            case VisualExchange.MODEL -> ItemModelStore.MAX_FILE;
            default -> throw new IOException("Unknown item appearance");
        };
    }

    private byte[] local(int kind,String key) throws IOException {
        int max = limit(kind);
        Path path = switch (kind) {
            case VisualExchange.INDEX -> file(key,false,".view");
            case VisualExchange.MODEL -> modelFile(key,false);
            default -> file(key,false);
        };
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return null;
        try (var in = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(max+1);
            if (data.length > max) throw new IOException("Oversized item appearance");
            return data;
        }
    }

    /** Called by the paired transport. Never consult another instance or relay a miss. */
    public static byte[] serve(int kind,String key) throws IOException {
        String localVersion = System.getProperty("nexus.adapterVersion","");
        if (!Features.ITEM_APPEARANCE || localVersion.isEmpty()) return null;
        if (kind != VisualExchange.INDEX && !localVersion.equals(version(key))) return null;
        if (kind == VisualExchange.MODEL && !Features.MODELS
                || kind == VisualExchange.ICON && !Features.ICONS && !Features.NAMES) return null;
        byte[] data;
        try { data = new ItemIconStore().local(kind,key); }
        catch (NoSuchFileException absent) { return null; }
        if (data == null) return null;
        if (kind == VisualExchange.INDEX) {
            if (!localVersion.equals(version(indexKey(data)))) return null;
        } else if (kind == VisualExchange.MODEL) {
            ItemModelStore.decode(data);
        } else {
            Picture icon = decode(data,Features.ICONS);
            // An older capture may have been written with different display settings.
            if (!Features.ICONS || !Features.NAMES)
                return encode(new Picture(Features.NAMES ? icon.name() : "",icon.rgba()));
        }
        return data;
    }

    byte[] load(int kind,String key) throws IOException {
        if (root != null) return local(kind,key);
        if (kind == VisualExchange.INDEX ? !reference(key) : version(key).isEmpty()) throw new IOException("Invalid icon key");
        int max = limit(kind);
        byte[] data = VisualExchange.fetch(kind,key);
        if (data != null && data.length > max) throw new IOException("Oversized item appearance");
        return data;
    }

    private static String indexKey(byte[] data) throws IOException {
        String key = new String(data,StandardCharsets.US_ASCII);
        if (version(key).isEmpty()) throw new IOException("Invalid image source");
        return key;
    }

    /** Disposable image index for a cold renderer. No inventory or NBT goes here. */
    public String source(String reference) throws IOException {
        byte[] data = load(VisualExchange.INDEX,reference);
        return data == null ? null : indexKey(data);
    }

    public void index(String reference,String key) throws IOException {
        if (version(key).isEmpty()) throw new IOException("Invalid image source");
        Path path=file(reference,true,".view");
        AtomicFiles.atomicBytes(path,key.getBytes(StandardCharsets.US_ASCII));
        trim(path.getParent(),".view");
        if (root == null) VisualExchange.published(key);
    }

    public Picture read(String key) throws IOException { return read(key,true); }

    public Picture read(String key, boolean pixels) throws IOException {
        byte[] data = load(VisualExchange.ICON,key);
        return data == null ? null : decode(data,pixels);
    }

    private static Picture decode(byte[] encoded, boolean pixels) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            int format = in.readInt();
            if (format != FORMAT && (pixels || format != LABEL)) throw new IOException("Unknown icon format");
            String name = in.readUTF();
            if (name.length() > 256) throw new IOException("Invalid item label");
            if (in.available() != (format == FORMAT ? BYTES : 0)) throw new IOException("Invalid item picture");
            if (!pixels) return new Picture(name,null);
            byte[] data = new byte[BYTES];
            in.readFully(data);
            return new Picture(name, data);
        }
    }

    private static byte[] encode(Picture picture) throws IOException {
        var bytes = new ByteArrayOutputStream(picture.rgba()==null ? 128 : BYTES + 128);
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(picture.rgba()==null ? LABEL : FORMAT);
            out.writeUTF(picture.name());
            if (picture.rgba()!=null) out.write(picture.rgba());
        }
        return bytes.toByteArray();
    }

    public void write(String key, Picture picture) throws IOException {
        Path path = file(key, true);
        AtomicFiles.atomicBytes(path, encode(picture));
        trim(path.getParent(),".icon");
    }

    private static void trim(Path directory,String extension) throws IOException {
        // 256 buckets of at most 240 fixed-size records keep the profile cache under 1 GiB.
        var files = new ArrayList<Path>();
        try (var entries = Files.newDirectoryStream(directory, "*"+extension)) {
            for (var entry : entries) {
                String name = entry.getFileName().toString();
                if (!name.endsWith(extension)) continue;
                String key=name.substring(0,name.length()-extension.length());
                if ((".view".equals(extension) ? reference(key) : !version(key).isEmpty())
                        && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) files.add(entry);
            }
        }
        if (files.size() > 240) {
            files.sort(Comparator.comparingLong(p -> p.toFile().lastModified()));
            for (int i = 0; i < files.size() - 224; i++) Files.deleteIfExists(files.get(i));
        }
    }
}
