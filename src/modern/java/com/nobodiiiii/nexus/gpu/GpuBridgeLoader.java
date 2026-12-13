package com.nobodiiiii.nexus.gpu;

import com.sun.nio.file.ExtendedOpenOption;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Lazily loads the release's only native component from a verified instance-local cache. */
public final class GpuBridgeLoader {
    private static final String RESOURCE = "/META-INF/nexus-native/windows-x86_64/";
    private static final String NAME = "nexus_gpu_bridge.dll";
    private static final int LIMIT = 512 * 1024;
    private static final Pattern MANIFEST = Pattern.compile(
        "\\{\"abi\":1,\"arch\":\"windows-x86_64\",\"sha256\":\"([0-9a-f]{64})\",\"size\":([0-9]{1,6})}\\n?");
    private static volatile Result loaded;

    public record Result(boolean available, String detail) {}

    static boolean available() { return loaded != null; }

    public static synchronized Result load(Path instance, boolean physicalClient) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        if (!physicalClient || !os.startsWith("windows") || !(arch.equals("amd64") || arch.equals("x86_64")))
            return new Result(false, "Win64 physical client required");
        if (loaded != null) return loaded;
        try {
            var manifest = MANIFEST.matcher(new String(resource("manifest.json", 512), StandardCharsets.US_ASCII));
            if (!manifest.matches()) throw new IOException("Invalid GPU bridge manifest");
            String sha = manifest.group(1);
            int size = Integer.parseInt(manifest.group(2));
            byte[] bytes = resource(NAME, LIMIT);
            verify(bytes, sha, size);
            Path instanceRoot = instance.toAbsolutePath().normalize();
            String drive = instanceRoot.getRoot().toString();
            if (drive.length() != 3 || drive.charAt(1) != ':') throw new IOException("GPU cache requires a local drive");
            checkedAncestors(instanceRoot);
            Path directory = directory(directory(directory(instanceRoot, "nexus"), "native"), sha);
            Path dll = directory.resolve(NAME);
            if (!Files.exists(dll, LinkOption.NOFOLLOW_LINKS)) publish(dll, bytes);
            checkedPath(dll, false);
            try (var file = FileChannel.open(dll, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS,
                    ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE)) {
                if (file.size() != size) throw new IOException("GPU cache size differs from manifest");
                ByteBuffer check = ByteBuffer.allocate(size);
                while (check.hasRemaining() && file.read(check) >= 0) {}
                if (check.hasRemaining()) throw new IOException("Truncated GPU cache file");
                verify(check.array(), sha, size);
                checkedAncestors(directory);
                checkedPath(dll, false);
                System.load(dll.toString());
                if (NativeGpuBridge.abiVersion() != NativeGpuBridge.ABI) throw new IOException("Unsupported native GPU ABI");
            }
            loaded = new Result(true, sha);
            return loaded;
        } catch (IOException | LinkageError | RuntimeException unavailable) {
            return new Result(false, unavailable.toString());
        }
    }

    private static byte[] resource(String name, int limit) throws IOException {
        try (var input = GpuBridgeLoader.class.getResourceAsStream(RESOURCE + name)) {
            if (input == null) throw new IOException("Missing native GPU resource " + name);
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("GPU resource exceeds its byte budget");
            return bytes;
        }
    }

    private static Path directory(Path parent, String child) throws IOException {
        Path next = parent.resolve(child);
        try { Files.createDirectory(next); }
        catch (FileAlreadyExistsException concurrent) { /* Verify the directory installed by the other JVM. */ }
        checkedPath(next, true);
        return next;
    }

    private static void checkedAncestors(Path path) throws IOException {
        Path current = path.getRoot();
        for (Path part : path) {
            current = current.resolve(part);
            checkedPath(current, true);
        }
    }

    private static void checkedPath(Path path, boolean directory) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isOther() || attributes.isSymbolicLink() || !path.equals(path.toRealPath())
            || (directory ? !attributes.isDirectory() : !attributes.isRegularFile()))
            throw new IOException("GPU cache path is redirected or has the wrong type: " + path);
    }

    private static void publish(Path target, byte[] contents) throws IOException {
        Path stage = Files.createTempFile(target.getParent(), ".nexus-", ".tmp");
        try {
            Files.write(stage, contents);
            checkedPath(stage, false);
            try { Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE); }
            catch (IOException concurrent) {
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw concurrent;
            }
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    private static void verify(byte[] bytes, String sha, int size) throws IOException {
        if (bytes.length != size || size < 128 || !sha.equals(digest(bytes))) throw new IOException("GPU bridge SHA-256 or size differs");
        var pe = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int header = pe.getInt(60);
        if (pe.getShort(0) != (short) 0x5a4d || header < 64 || header > size - 26 || pe.getInt(header) != 0x4550
            || pe.getShort(header + 4) != (short) 0x8664 || (pe.getShort(header + 22) & 0x2000) == 0
            || pe.getShort(header + 24) != 0x20b) throw new IOException("GPU bridge is not a Win64 PE32+ DLL");
    }

    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private GpuBridgeLoader() {}
}
