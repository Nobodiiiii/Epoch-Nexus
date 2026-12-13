package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.runtime.LoopbackHub;

import java.nio.file.Path;

/** World and instance identity shared by the native adapters and the local relay. */
public final class AutoRuntime {
    private static volatile LoopbackHub.Lease remote;
    private static Path control;

    private AutoRuntime() {}

    public static boolean managed() { return remote != null; }
    public static String activeSessionId() { return System.getProperty("nexus.sessionId", ""); }

    public static synchronized void initialize(Path gameDir, String version, InstanceLock lock) {
        Path game = gameDir.toAbsolutePath().normalize();
        control = game.resolve("nexus/control");
        System.setProperty("nexus.adapterVersion", version);
        System.setProperty("nexus.minecraftRoot", game.toString());
        System.setProperty("nexus.instanceId", lock.id());
        System.setProperty("nexus.controlDir", control.toString());
    }

    public static synchronized Path controlDirectory() {
        if (control == null) throw new IllegalStateException("Epoch Nexus profile lock is not initialized");
        return control;
    }

    public static void bindWorld(WorldBinding binding) {
        System.setProperty("nexus.worldId", binding.worldId);
        System.setProperty("nexus.ipcAuthority", binding.authority);
    }

    public static void adopt(LoopbackHub.Lease lease) {
        var data = lease.settings();
        System.setProperty("nexus.sessionId", lease.session());
        System.setProperty("nexus.worldId", data.get("worldId").getAsString());
        System.setProperty("nexus.ipcAuthority", data.get("authority").getAsString());
        System.setProperty("nexus.saveMounted", "false");
        remote = lease;
    }

    public static LoopbackHub.Lease remote() { return remote; }

    static LoopbackHub.Lease remote(Path root, String world) {
        var selected = remote;
        if (selected == null) return null;
        var data = selected.settings();
        return world.equals(data.get("worldId").getAsString()) &&
            root.equals(Path.of(data.get("authority").getAsString()).toAbsolutePath().normalize()) ? selected : null;
    }

    public static void endRemote() {
        remote = null;
        System.clearProperty("nexus.saveMounted");
        worldStopped();
    }

    public static void worldStopped() {
        if (managed()) return;
        System.clearProperty("nexus.sessionId");
        System.clearProperty("nexus.worldId");
        System.clearProperty("nexus.transactionId");
        System.clearProperty("nexus.ipcAuthority");
        System.clearProperty("nexus.mountCheckpoint");
    }
}
