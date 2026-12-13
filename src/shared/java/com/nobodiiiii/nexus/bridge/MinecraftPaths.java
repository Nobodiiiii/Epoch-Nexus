package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.*;

/** Resource paths relative to the active game profile. */
public final class MinecraftPaths {
    private MinecraftPaths() {}

    public static Path configuredRoot() {
        String root = System.getProperty("nexus.minecraftRoot", System.getenv().getOrDefault("NEXUS_MINECRAFT_ROOT", ""));
        return root.isEmpty() ? null : Paths.get(root).toAbsolutePath().normalize();
    }

    public static Path epoch() {
        Path root = configuredRoot();
        return (root == null ? Path.of(".").toAbsolutePath().normalize() : root).resolve("nexus");
    }

    public static Path resolve(Path minecraftRoot, String value) throws IOException {
        if (value == null || value.isEmpty()) throw new IOException("缺少 Epoch Nexus 路径");
        try {
            Path path = Paths.get(value);
            if (minecraftRoot == null || path.getRoot() != null) throw new IOException("无法定位 Epoch Nexus 相对路径 " + value);
            Path root = minecraftRoot.toAbsolutePath().normalize();
            Path resolved = root.resolve(path).normalize();
            if (!resolved.startsWith(root)) throw new IOException("Epoch Nexus 相对路径超出当前实例目录 " + value);
            return resolved;
        } catch (InvalidPathException malformed) {
            throw new IOException("无效的 Epoch Nexus 路径 " + value, malformed);
        }
    }
}
