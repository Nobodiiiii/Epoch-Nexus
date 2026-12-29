package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.box.BlockBoxMounts;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldStem;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource.LevelStorageAccess;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Track the native storage handle through asynchronous world open and the final stop event. */
public final class ZoneNativeStorage {
    private static final Set<LevelStorageAccess> OPENING = Collections.newSetFromMap(new WeakHashMap<>());
    private static final java.lang.reflect.Field SERVER_STORAGE = NativeField.find("zone storage",
        MinecraftServer.class, "storageSource", "f_129744_");

    private ZoneNativeStorage() {}
    private record Opening(Path root,com.nobodiiiii.nexus.zone.ZoneBounds bounds) {}
    private static volatile Opening opening;

    // Mod initialization can request a chunk before LevelEvent.Load publishes the Session.
    static com.nobodiiiii.nexus.zone.ZoneBounds opening(Path root) {
        var value=opening;
        return value!=null && value.root.equals(root.toAbsolutePath().normalize()) ? value.bounds : null;
    }

    public static LevelStorageAccess track(LevelStorageAccess access, String name) {
        if (access != null && WorldAccess.trackOpeningStorage(name, access)) OPENING.add(access);
        return access;
    }

    /** The synchronous loader has not yet acquired the level storage handle. */
    public static boolean select(String name) {
        return AutoRuntime.managed() || allowed(Minecraft.getInstance().getLevelSource().getBaseDir().resolve(name));
    }

    private static boolean allowed(Path root) {
        try {
            opening=null;
            if (!Features.SESSION) BlockBoxMounts.checkOffline(root, Nexus.VERSION);
            else {
                var layout=BlockBoxMounts.checkMain(root,Nexus.VERSION,System.getProperty("nexus.instanceId"));
                if (layout!=null && !layout.bounds().generated().isEmpty())
                    opening=new Opening(root.toAbsolutePath().normalize(),layout.bounds());
            }
            return true;
        } catch (IOException | RuntimeException invalid) {
            if (Nexus.bridge() != null) Nexus.bridge().diagnostics.put("worldSelectionError",invalid.toString());
            NexusLog.ERROR.log("Refused world " + root + " " + invalid);
            var client = Minecraft.getInstance();
            client.setScreen(new AlertScreen(() -> client.setScreen(new TitleScreen()),
                NexusScreen.literal("Epoch Nexus"),NexusScreen.literal(String.valueOf(invalid.getMessage()))));
            return false;
        }
    }

    public static boolean start(LevelStorageAccess access, WorldStem stem) {
        if (OPENING.remove(access)) {
            if (WorldAccess.claimOpeningStorage(access)) return true;
        } else if (AutoRuntime.managed() || allowed(access.getLevelPath(LevelResource.ROOT))) return true;
        try (access; stem) {
            return false;
        } catch (IOException | RuntimeException failure) {
            if (Nexus.bridge() != null) Nexus.bridge().diagnostics.put("zoneCloseError", failure.toString());
            return false;
        }
    }

    static void closeStopped(MinecraftServer server) {
        if (SERVER_STORAGE == null) return;
        try {
            ((LevelStorageAccess) SERVER_STORAGE.get(server)).close();
        } catch (IOException | IllegalAccessException | RuntimeException failure) {
            if (Nexus.bridge() != null) Nexus.bridge().diagnostics.put("zoneCloseError", failure.toString());
        }
    }
}
