package com.nobodiiiii.nexus.bridge;

import java.io.*;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Supplier;

/** Fingerprint the installed mod set once per adapter and combine it with the active rules. */
public final class ProjectionCache {
    private static final Map<Class<?>,String> CODE = new HashMap<Class<?>,String>();
    private static final Map<Class<?>,Supplier<Path>> ARCHIVES = new HashMap<>();
    private ProjectionCache() {}

    /** Mod loaders with virtual code sources can supply the actual installed archive. */
    public static synchronized void archive(Class<?> adapter, Supplier<Path> path) {
        ARCHIVES.put(adapter,path);
        CODE.remove(adapter);
    }

    /** Null disables native reuse when the optional code fingerprint cannot be read. */
    public static String stamp(Class<?> adapter) throws IOException {
        // Rule errors still propagate: they affect conversion correctness, not only caching.
        return stamp(adapter, CompatibilityRules.load(CompatibilityRules.directory()).fingerprint);
    }
    public static String stamp(Class<?> adapter, String rulesVersion) {
        String code = code(adapter); return code == null ? null : code + ":" + rulesVersion;
    }

    static synchronized Path archivePath(Class<?> adapter) throws Exception {
        Supplier<Path> installedArchive = ARCHIVES.get(adapter);
        Path archive;
        if (installedArchive != null) archive = installedArchive.get().toAbsolutePath();
        else {
            CodeSource source = adapter.getProtectionDomain().getCodeSource();
            if (source == null) throw new IOException("Missing adapter origin");
            URL url = source.getLocation();
            if ("jar".equalsIgnoreCase(url.getProtocol())) url = ((JarURLConnection)url.openConnection()).getJarFileURL();
            archive = Paths.get(url.toURI());
        }
        if (!Files.isRegularFile(archive)) throw new IOException("Install the adapter to enable native cache reuse");
        return archive;
    }

    static byte[] digest(Path jar) throws IOException, NoSuchAlgorithmException {
        MessageDigest contents = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(jar)) {
            byte[] buffer = new byte[64 * 1024];
            for (int read; (read = stream.read(buffer)) >= 0;) contents.update(buffer, 0, read);
        }
        return contents.digest();
    }

    private static synchronized String code(Class<?> adapter) {
        if (CODE.containsKey(adapter)) return CODE.get(adapter);
        try {
            Path archive = archivePath(adapter);
            String digest = modsDigest(archive.getParent());
            CODE.put(adapter, digest);
            return digest;
        } catch (Exception error) {
            // Recompute from authority normally; failure of an optimization must not stop loading.
            CODE.put(adapter, null);
            NexusLog.WARNING.log("Native terrain cache disabled for " + adapter.getName() + ": " + error);
            return null;
        }
    }

    private static String modsDigest(Path mods) throws IOException, NoSuchAlgorithmException {
        MessageDigest identity = MessageDigest.getInstance("SHA-256");
        try (var jars = Files.list(mods)) {
            for (Path jar : jars.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).sorted().toList()) {
                identity.update(jar.getFileName().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                identity.update((byte) 0);
                identity.update(digest(jar));
            }
        }
        return HexFormat.of().formatHex(identity.digest());
    }

    public static boolean reusable(String world, String expectedWorld, long revision, long latest,
            String savedStamp, String currentStamp) {
        return expectedWorld.equals(world) && revision > 0 && revision == latest
                && currentStamp != null && currentStamp.equals(savedStamp);
    }
}
