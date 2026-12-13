package com.nobodiiiii.nexus.bridge;

import java.nio.file.Files;
import java.nio.file.Path;

public final class ProjectionCacheTest {
    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path mods=Files.createTempDirectory("nexus-projection-cache-");
        try {
            Path archive = Files.write(mods.resolve("epoch_nexus.jar"), new byte[]{1});
            ProjectionCache.archive(ProjectionCacheTest.class, () -> archive);
            String first = ProjectionCache.stamp(ProjectionCacheTest.class, "rules");
            check(first != null && first.matches("[a-f0-9]{64}:rules"), "missing mod fingerprint");
            Files.write(archive, new byte[]{2});
            ProjectionCache.archive(ProjectionCacheTest.class, () -> archive);
            String changed = ProjectionCache.stamp(ProjectionCacheTest.class, "rules");
            check(changed != null && !first.equals(changed), "same-size mod replacement reused stale fingerprint");
            Files.write(mods.resolve("another.JAR"), new byte[]{1});
            ProjectionCache.archive(ProjectionCacheTest.class, () -> archive);
            check(!changed.equals(ProjectionCache.stamp(ProjectionCacheTest.class, "rules")), "added mod missed by fingerprint");
            Files.delete(archive);
            ProjectionCache.archive(ProjectionCacheTest.class, () -> archive);
            check(ProjectionCache.stamp(ProjectionCacheTest.class, "rules") == null, "missing archive enabled reuse");
            System.out.println("PASS physical mod archive and projection fingerprint");
        } finally { TestFiles.deleteTree(mods); }
    }
}
