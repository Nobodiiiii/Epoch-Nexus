package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Pure native gameplay/server/input platform contract.
 * Discovery, leases, ownership authority and world state live in the session layer;
 * OS windowing, viewport geometry, rendering and GPU presentation live in RenderPlatform.
 */
interface SessionPlatform {
    record Host(Object serverIdentity, Path save, String name, UUID player) {}

    interface Commands {
        JsonObject player(BridgeFiles.Command command) throws Exception;
        JsonObject prepared(ZoneHandoffControl.Message message) throws Exception;
    }

    String version();
    default String loader() { return "Forge"; }
    String translate(String key);
    void debugMessage(String text);
    void debugSummary(String title,String details);
    BridgeFiles bridge();
    Host eligibleHost();
    boolean hasLevel();
    boolean hasServer();
    boolean published();
    boolean title();
    boolean paused();
    void execute(Runnable work);
    /** Dispatch device callbacks on the client loop before the next frame, independently of game ticks. */
    default void executeInput(Runnable work) { execute(work); }
    boolean submit(Consumer<Commands> work);

    void tickInput();
    void cross(ZoneHandoffControl.Message message, boolean returned);
    void screen(LoopbackHub.Lease lease, JsonObject data, boolean input);
    void detach();
    void leaveWorld();
    void returnToMenu();
}
