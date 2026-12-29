package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * Optional presentation observer registered by the rendering layer.
 * World and session logic execute identically when {@link #NONE} is installed (headless mode).
 */
interface ZonePresentationHooks {
    record FocusStatus(boolean focused, String waitingFor) {}

    ZonePresentationHooks NONE = new ZonePresentationHooks() {};

    default void onMainStarted(ZoneSessionState owner) {}
    default void onMainClosed(ZoneSessionState owner) {}
    default void onFrameSyncChanged(ZoneSessionState owner, boolean smooth) {}
    default void onRemoteAdopted(LoopbackHub.Lease grant, ZoneSessionState state) {}
    default void onRemoteStopped(ZoneSessionState owner) {}
    default void onStateChanged(ZoneSessionState owner, ZoneSessionState.State state) {}
    default void onWarmLanding(ZoneSessionState owner, ChunkKey landing) {}
    default void onPeerReset(ZoneSessionState owner) {}
    default void onVisuals(String peer, ZoneBoxLink link) throws IOException {}
    default void onFrameControl(ZoneSessionState owner, LoopbackHub.FrameControl link, BooleanSupplier current) throws IOException {}
    default FocusStatus probeFocus(ZoneSessionState owner, long epoch, boolean toMain) { return new FocusStatus(true, "headless"); }
    default String transportName(ZoneSessionState owner) { return "headless"; }
    default boolean presentationReady() { return true; }
    default boolean localForeground() { return true; }
    default void wake() {}
}
