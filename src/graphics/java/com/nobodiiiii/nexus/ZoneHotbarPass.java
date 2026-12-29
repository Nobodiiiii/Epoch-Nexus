package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** Displays the other client's native hotbar. Menus always have priority on the final lane. */
abstract class ZoneHotbarPass<T> implements AutoCloseable {
    private final ScreenOverlay overlay = new ScreenOverlay();
    private final List<T> previous = new ArrayList<>(9), saved = new ArrayList<>(9);
    private String encoded, decoded;
    private List<T> models;
    private int priorSlot;
    private ZoneFrameSync.Config config;
    private ZoneFrameSync.Hotbar bar;
    private ZoneGpuFrames transport;
    private ZoneGpuFrames.Image image;
    private boolean foreground, capturing;
    private long sequence, nextCapture;

    abstract int selected();
    abstract void select(int slot);
    abstract T get(int slot);
    abstract void set(int slot, T item);
    abstract T copy(T item);
    abstract boolean same(T a, T b);
    abstract String encode(List<T> items) throws Exception;
    abstract List<T> decode(String items) throws Exception;

    private String contents() throws Exception {
        for (int i = 0; i < 9; ++i) {
            if (previous.size() == 9 && same(previous.get(i), get(i))) continue;
            previous.clear();
            for (int slot = 0; slot < 9; ++slot) previous.add(copy(get(slot)));
            encoded = null;
            encoded = encode(previous);
            break;
        }
        return encoded;
    }

    int prepare(ZoneFrameSync sync, ZoneFrameSync.Config current, boolean requested, int menu) {
        if (!Features.LEGACY_INVENTORY) return menu;
        boolean local = sync.ownsAuthority(current);
        boolean connected = current != null && current.gpu() && sync.peerConnected();
        if (local) {
            try {
                if (connected && requested && menu == 0) sync.requestHotbar(current, selected(), contents());
                else sync.requestHotbar(current, 0, null);
            } catch (Exception failure) {
                sync.requestHotbar(current, 0, null);
                error(failure);
            }
        }
        var next = connected && menu == 0 ? sync.hotbar(current) : null;
        if (next != bar || transport != sync.gpu() || next == null || config == null
                || !config.sameTransport(current) || config.uiEpoch() != current.uiEpoch()) {
            releaseImage();
            nextCapture = 0;
            sequence = 0;
        }
        foreground = local;
        config = current;
        bar = next;
        transport = sync.gpu();
        return bar == null ? menu : bar.revision();
    }

    boolean due() {
        return !foreground && bar != null && transport != null && !capturing && System.nanoTime() >= nextCapture;
    }

    // Only the observer's client-side display slots are borrowed, for the native HUD call.
    // Preserve the exact object identities, including empty slots. No container or server update.
    boolean begin(int width, int height, boolean stencil, IntSupplier target, IntConsumer redirect) {
        if (!due() || width != config.nativeWidth() || height != config.nativeHeight()
                || ScreenOverlay.capturingScreen()) return false;
        nextCapture = System.nanoTime() + 100_000_000L;
        try {
            if (!bar.items().equals(decoded)) {
                models = decode(bar.items());
                if (models.size() != 9) throw new IllegalArgumentException("Invalid display inventory");
                decoded = bar.items();
            }
            priorSlot = selected();
            saved.clear();
            for (int i = 0; i < 9; ++i) saved.add(get(i));
            capturing = true;
            overlay.startScreen(width, height, stencil, target, redirect);
            for (int i = 0; i < 9; ++i) set(i, copy(models.get(i)));
            select(bar.slot());
            return true;
        } catch (Exception | LinkageError failure) {
            end(false);
            error(failure);
            return false;
        }
    }

    void end(boolean publish) {
        if (!capturing) return;
        capturing = false;
        try {
            for (int i = 0; i < 9; ++i) set(i, saved.get(i));
            select(priorSlot);
        } finally {
            saved.clear();
            overlay.restore();
        }
        if (!publish) return;
        var stamp = config.uiStamp(ZoneScreenWire.sample(bar.revision(), ++sequence));
        if (overlay.publish(transport,stamp))
            ZoneRenderSession.diagnostic("zoneHotbarCaptured", bar.slot());
    }

    boolean paint(int target) {
        if (!foreground || bar == null || transport == null) return false;
        var stamp = config.uiStamp(ZoneScreenWire.sample(bar.revision(), 1));
        var fresh = transport.acquireLatest(Lane.FINAL, stamp,
            id -> ZoneScreenWire.matches(id, bar.revision()) && (image == null || id > image.stamp().cameraSampleId()));
        if (fresh != null) {
            releaseImage();
            image = fresh;
            ZoneRenderSession.diagnostic("zoneHotbarPresented", bar.slot());
        }
        return image != null && overlay.paintScreenTexture(image.texture(0), stamp.width(), stamp.height(), target);
    }

    private static void error(Throwable failure) {
        ZoneRenderSession.diagnostic("zoneHotbarError", failure.toString());
    }

    private void releaseImage() {
        if (image != null) image.close();
        image = null;
    }

    @Override public void close() {
        end(false);
        releaseImage();
        overlay.close();
        previous.clear();
        models = null;
        encoded = decoded = null;
        bar = null;
        config = null;
        transport = null;
    }
}
