package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public final class InstanceIdentityTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("epoch-nexus-identity-").toRealPath();
        try {
            Path registry = root.resolve("registry");
            String version = "1.20.1";
            Path a = Files.createDirectories(root.resolve("one/.minecraft/versions/same"));
            Path b = Files.createDirectories(root.resolve("two/.minecraft/versions/same"));
            String id;
            try (var host = InstanceLock.acquire(a, version, registry);
                 var other = InstanceLock.acquire(b, version, registry)) {
                id = host.id();
                check(UUID.fromString(id).version() == 4 && !id.equals(other.id()), "independent profiles");
                check(!Files.readString(a.resolve("nexus/instance.json")).contains("same"), "identity has no path");
            }
            Path moved = Files.move(a, root.resolve("renamed"));
            Path copy = Files.createDirectory(root.resolve("copy"));
            Files.createDirectory(copy.resolve("nexus"));
            Files.copy(moved.resolve("nexus/instance.json"), copy.resolve("nexus/instance.json"));
            try (var host = InstanceLock.acquire(moved, version, registry)) {
                check(host.id().equals(id), "identity must survive moving or renaming");
                try (var duplicate = InstanceLock.acquire(copy, version, registry)) {
                    throw new AssertionError("concurrent cloned identity allowed");
                } catch (IOException expected) { check(expected.getMessage().contains("Duplicate"), "duplicate diagnostic"); }
                Files.delete(copy.resolve("nexus/instance.json"));
                try (var independent = InstanceLock.acquire(copy, version, registry)) {
                    check(!independent.id().equals(host.id()), "fresh identity after copying just the profile data");
                }
            }
            Path invalid = moved.resolve("nexus/instance.json");
            Files.writeString(invalid, "{}");
            try (var ignored = InstanceLock.acquire(moved, version, registry)) {
                throw new AssertionError("damaged identity was replaced");
            } catch (IOException expected) { check(Files.readString(invalid).equals("{}"), "identity was overwritten"); }
            System.out.println("PASS persistent UUID, profile rename, independent launchers and duplicate exclusion");
        } finally { TestFiles.deleteTree(root); }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
