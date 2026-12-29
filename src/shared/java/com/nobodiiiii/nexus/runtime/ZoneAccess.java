package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** All checks are scoped to the selected save or the local profile. Never follow an offered link. */
public final class ZoneAccess {
    private ZoneAccess() {}

    private static Path local(String raw) throws IOException {
        Path path = Path.of(raw);
        if (!path.isAbsolute() || !path.normalize().equals(path)
            || (path.getFileSystem().getSeparator().equals("\\") && path.getRoot().toString().length() != 3))
            throw new IOException("Expected an absolute local Epoch Nexus path");
        return path;
    }

    private static void check(Path path, boolean folder) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther() || !path.equals(path.toRealPath())
            || (folder ? !attributes.isDirectory() : !attributes.isRegularFile()) || !Files.isReadable(path))
            throw new IOException("Epoch Nexus save path is redirected or unreadable");
    }

    private static void writable(Path root, String... children) throws IOException {
        check(root, true);
        for (String child : children) {
            var next = root.resolve(child);
            if (Files.notExists(next, NOFOLLOW_LINKS)) break;
            check(next, true);
            root = next;
        }
        if (!Files.isWritable(root)) throw new AccessDeniedException("Epoch Nexus save directory");
    }

    public static WorldBinding mainBinding(String root, String worldId, String authority) throws IOException {
        Path main = local(root);
        Path meta = main.resolve("nexus");
        Path bindingPath = meta.resolve("main-binding.json");
        Path expected = meta.resolve("authority").resolve(UUID.fromString(worldId).toString());
        if (!expected.equals(local(authority))) throw new IOException("Unexpected Epoch Nexus authority");
        check(main, true);
        check(meta, true);
        check(bindingPath, false);
        var binding = WorldBinding.read(bindingPath);
        if (!worldId.equals(binding.worldId) || !main.equals(local(binding.sourceWorld))
            || !expected.equals(local(binding.authority))) throw new IOException("Epoch Nexus world binding mismatch");
        return binding;
    }

    public static void preflight(JsonObject data) throws IOException {
        String scope = ZoneProtocol.requireScope(data.get("scope").getAsString());
        if (ZoneProtocol.MAIN.equals(scope)) throw new IOException("Missing zone identity");
        String zone = UUID.fromString(scope.substring(5)).toString();
        boolean box = data.has("boxNative");
        if (box == data.has("columnNative")) throw new IOException("Expected a single zone storage type");
        var binding = mainBinding(data.get(box ? "boxNative" : "columnNative").getAsString(),
            data.get("worldId").getAsString(), data.get("authority").getAsString());
        var root = Path.of(binding.sourceWorld).resolve("nexus");
        if (box) {
            writable(root,"box-zones",zone);
            if (data.has("boxVersion")) {
                var version = data.get("boxVersion").getAsString();
                if (!com.nobodiiiii.nexus.bridge.GameVersion.supports(version,
                        com.nobodiiiii.nexus.bridge.GameVersion.Feature.NATIVE_BOX)) throw new IOException("无效原生目录版本");
                writable(root,"owners",version,"peer-world","nexus");
            } else writable(root,"owners");
        } else writable(root,"column-zones",zone,"peer-world","nexus");
    }
}
