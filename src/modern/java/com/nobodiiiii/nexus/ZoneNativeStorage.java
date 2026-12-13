package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldStem;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;

import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Track the native storage handle through asynchronous world open and the final stop event. */
public final class ZoneNativeStorage {
    private static final Set<LevelStorageAccess> OPENING = Collections.newSetFromMap(new WeakHashMap<>());
    private static final java.lang.reflect.Field SERVER_STORAGE = NativeField.find("zone storage",
        MinecraftServer.class, "storageSource", "f_129744_");

    private ZoneNativeStorage() {}

    public static LevelStorageAccess track(LevelStorageAccess access, String name) {
        if (access != null && WorldAccess.trackOpeningStorage(name, access)) OPENING.add(access);
        return access;
    }

    public static boolean start(LevelStorageAccess access, WorldStem stem) {
        if (!OPENING.remove(access) || WorldAccess.claimOpeningStorage(access)) return true;
        try (access; stem) {
            return false;
        } catch (IOException | RuntimeException failure) {
            Nexus.bridge().diagnostics.put("zoneCloseError", failure.toString());
            return false;
        }
    }

    static void closeStopped(MinecraftServer server) {
        if (SERVER_STORAGE == null) return;
        try {
            ((LevelStorageAccess) SERVER_STORAGE.get(server)).close();
        } catch (IOException | IllegalAccessException | RuntimeException failure) {
            Nexus.bridge().diagnostics.put("zoneCloseError", failure.toString());
        }
    }
}
