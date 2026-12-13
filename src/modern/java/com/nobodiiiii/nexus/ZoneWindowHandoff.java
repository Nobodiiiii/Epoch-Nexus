package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.List;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;
import static org.lwjgl.glfw.GLFW.*;

/** The old front buffer stays visible until the new owner has swapped a native frame and taken focus. */
final class ZoneWindowHandoff {
    private static final long RETRY = 30_000_000L;

    record Held(int mask, List<Integer> scans) {
        Held {
            scans = List.copyOf(scans);
            if (scans.size() != 7 || (mask & ~127) != 0) throw new IllegalArgumentException("Invalid held movement mask");
            for (int i = 0; i < scans.size(); i++) {
                int scan = scans.get(i);
                if (scan < 0 || scan > 0x1ff || ((mask & (1 << i)) != 0) != (scan != 0))
                    throw new IllegalArgumentException("Invalid held movement scan");
            }
        }
    }

    record Grant(long epoch, long resource, long sequence, Held held) {}

    record Status(WindowInfo window, UiGeometry geometry, boolean front, long frontEpoch,
                  long readyEpoch, long readyResource, Grant grant, BorderlessWindow.Restore restore) {
        static Status read(JsonObject data) {
            var geometry = data.getAsJsonObject("geometry");
            var saved = data.getAsJsonObject("restore");
            var restore = saved == null ? null : new BorderlessWindow.Restore(integer(saved, "x"), integer(saved, "y"),
                integer(saved, "width"), integer(saved, "height"), saved.get("maximized").getAsBoolean());
            var offer = data.getAsJsonObject("grant");
            Grant grant = null;
            if (offer != null) {
                var held = offer.getAsJsonObject("held");
                var scans = new ArrayList<Integer>();
                for (var scan : held.getAsJsonArray("scans")) scans.add(scan.getAsBigDecimal().intValueExact());
                grant = new Grant(number(offer, "epoch"), number(offer, "resource"), number(offer, "sequence"),
                    new Held(integer(held, "mask"), scans));
                if (grant.epoch < 1 || grant.resource < 0 || grant.sequence < 1)
                    throw new IllegalArgumentException("Invalid foreground grant");
            }
            var encoded = data.getAsJsonObject("window");
            var window = new WindowInfo(number(encoded, "hwnd"), integer(encoded, "pid"), integer(encoded, "flags"),
                integer(encoded, "left"), integer(encoded, "top"), integer(encoded, "right"), integer(encoded, "bottom"));
            return new Status(window, geometry == null ? null : UiGeometry.read(geometry), data.get("front").getAsBoolean(),
                number(data, "frontEpoch"), number(data, "readyEpoch"), number(data, "readyResource"), grant, restore);
        }

        private static long number(JsonObject data, String key) { return data.get(key).getAsBigDecimal().longValueExact(); }
        private static int integer(JsonObject data, String key) { return Math.toIntExact(number(data, key)); }

        boolean ready(ZoneFrameSync.Config config) {
            return readyEpoch == config.epoch() && readyResource == config.layout().resourceEpoch;
        }

        boolean granted(ZoneFrameSync.Config config) {
            return grant != null && grant.epoch == config.epoch() && grant.resource == config.layout().resourceEpoch;
        }

        static boolean focused(Status window, ZoneFrameSync.Config config) {
            return window != null && config != null && window.front && window.frontEpoch == config.epoch()
                && window.ready(config) && window.window.foreground();
        }
    }

    private final ZoneFrameSync sync;
    private boolean front;
    private long frontEpoch = -1, readyEpoch = -1, readyResource = -1;
    private long nextGrant, grantSequence, triedGrant;
    private Grant grant;
    private WindowInfo alignedTo;
    private boolean parked;
    private long visibleOnlyResource = -1;

    ZoneWindowHandoff(ZoneFrameSync sync, boolean front) {
        this.sync = sync;
        this.front = front;
    }

    boolean front() { return front; }

    // Run on the window owner even when the other process (and its HWND) has disappeared.
    void restore(long handle) {
        if (!parked) return;
        int focus = glfwGetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW);
        try {
            glfwSetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW, GLFW_FALSE);
            glfwShowWindow(handle);
        } finally {
            glfwSetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW, focus);
        }
        parked = false;
        alignedTo = null;
        Nexus.bridge().diagnostics.put("zoneWindowVisible", glfwGetWindowAttrib(handle, GLFW_VISIBLE));
    }

    static boolean mayPark(Status peer, ZoneFrameSync.Config config, boolean front, boolean owns, WindowInfo local) {
        return !front && !owns && !local.foreground() && !local.iconic() && config != null
            && peer != null && peer.front && peer.frontEpoch == config.epoch() && peer.ready(config)
            && peer.window.visible() && !peer.window.iconic();
    }

    void update(Minecraft client, ZoneFrameSync.Config config, UiGeometry geometry, boolean painted) {
        var peer = sync.peerWindow();
        if (parked && (config == null || peer == null)) restore(client.getWindow().getWindow());
        var local = NativeGpuBridge.windowInfo();
        if (local == null) return;
        boolean owns = sync.ownsAuthority(config);
        boolean matching = config != null && geometry != null && geometry.viewWidth() == config.nativeWidth()
            && geometry.viewHeight() == config.nativeHeight();
        boolean sized = matching && !local.iconic() && local.visible();
        if (!sized) readyEpoch = readyResource = -1;
        if (painted && owns && sized) {
            readyEpoch = config.epoch();
            readyResource = config.layout().resourceEpoch;
            if (front) frontEpoch = readyEpoch;
        }
        if (peer != null && peer.window != null) {
            if (config != null && front && !owns && peer.front && peer.frontEpoch == config.epoch()) {
                front = false;
                grant = null;
            }
            if (!front && peer.front) {
                if (!peer.window.iconic() && BorderlessWindow.follow(client, peer.restore)) {
                    alignedTo = null;
                    readyEpoch = readyResource = -1;
                    local = NativeGpuBridge.windowInfo();
                    if (local == null) return;
                }
                // Some drivers stop reporting a usable framebuffer on a hidden window. Fall
                // back to the original visible pair for that resource instead of cycling visibility.
                if (parked && config != null && (!matching || !geometry.pixelAligned()) && local.aligned(peer.window))
                    visibleOnlyResource = config.layout().resourceEpoch;
                boolean hide = matching && geometry.pixelAligned() && config.layout().resourceEpoch != visibleOnlyResource
                    && sync.parkWindow(config) && mayPark(peer, config, front, owns, local);
                if (peer.window.iconic()) alignedTo = null;
                else if (local.iconic() || local.visible() == hide || !local.aligned(peer.window) || !peer.window.equals(alignedTo)) {
                    // Keep the same client rectangle even while hidden so remote rendering stays pixel-aligned.
                    if (sync.transferWindow(peer.window, hide ? WINDOW_PARK : WINDOW_ALIGN)) {
                        alignedTo = peer.window;
                        parked = hide;
                        if (hide) readyEpoch = readyResource = -1;
                    }
                    local = NativeGpuBridge.windowInfo();
                    if (local == null) return;
                    Nexus.bridge().diagnostics.put("zoneWindowVisible", local.visible() ? 1 : 0);
                }
            }
            if (config != null && local.aligned(peer.window)) {
                if (front && !owns && local.foreground() && peer.ready(config) && System.nanoTime() >= nextGrant) {
                    nextGrant = System.nanoTime() + RETRY;
                    if (sync.transferWindow(peer.window, WINDOW_ALLOW)) {
                        grant = new Grant(config.epoch(), config.layout().resourceEpoch, ++grantSequence,
                            ZoneInputRouter.heldMovement());
                    }
                } else if (!front && owns && readyEpoch == config.epoch() && readyResource == config.layout().resourceEpoch) {
                    var offer = peer.granted(config) ? peer.grant : null;
                    boolean focused = local.foreground();
                    if (!focused && offer != null && triedGrant != offer.sequence) {
                        triedGrant = offer.sequence;
                        focused = sync.transferWindow(peer.window, WINDOW_RAISE);
                        Nexus.bridge().diagnostics.put("zoneWindowRaise", focused ? "OK" : "NGB_PENDING");
                    }
                    if (focused) {
                        front = true;
                        frontEpoch = config.epoch();
                        ZoneInputRouter.arrived(client, offer == null ? null : offer.held);
                        local = NativeGpuBridge.windowInfo();
                        if (local == null) return;
                    }
                }
            }
        }
        sync.window(new Status(local, geometry, front, frontEpoch, readyEpoch, readyResource, grant, BorderlessWindow.restoreBounds()));
        Nexus.bridge().diagnostics.put("zoneForegroundEpoch", front ? frontEpoch : -1);
        Nexus.bridge().diagnostics.put("zoneWindowFocused", local.foreground());
    }
}
