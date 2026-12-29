package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;

import java.util.concurrent.*;

/** Client-thread state survives the submitting screen. Never wait for a coordinator reply here. */
final class ZoneCreation {
    record Notice(String key, String failure) {}

    private ZonePanelService.Endpoint endpoint;
    private ZoneBounds draft;
    private CompletableFuture<String> result;
    private String lastHint;

    boolean pending() { return result != null; }

    // A successful edit or a rolled-back preview can advance the layout before the
    // reply arrives. Keep the initiating player's result across that revision only.
    private boolean samePlayer(ZonePanelService.Endpoint current) {
        return current != null && endpoint != null && current.coordinator() == endpoint.coordinator()
            && current.peer() == endpoint.peer() && current.epoch() == endpoint.epoch()
            && current.player().equals(endpoint.player());
    }

    void start(ZonePanelService.Endpoint target, ZonePanelState.Action action, ZoneBounds bounds, Runnable close) {
        if (!pending() || !samePlayer(target)) {
            endpoint = target;
            draft = action.bounds() == null ? null : bounds;
            try { result = ZonePanelService.submit(target, action); }
            catch (RejectedExecutionException stopped) { result = CompletableFuture.failedFuture(stopped); }
        }
        lastHint = null;
        close.run();
    }

    String hint() {
        var host = endpoint.coordinator();
        if (draft == null || host == null) return "epoch_nexus.gui.pending";
        var box = host.box();
        if (box == null) return "epoch_nexus.tuner.preparing";
        if (!host.online()) return "epoch_nexus.tuner.connecting";
        return box.state() == BlockBoxManifest.State.CREATING ? "epoch_nexus.gui.box_phase.CREATING" : "epoch_nexus.tuner.syncing";
    }

    Notice poll(ZonePanelService.Endpoint current, ZoneBounds selectedDraft, Runnable resetSelection) {
        if (!pending()) return null;
        if (!samePlayer(current)) {
            clear();
            return null;
        }
        if (!result.isDone()) {
            String next = hint();
            if (next.equals(lastHint)) return null;
            lastHint = next;
            return new Notice(next, null);
        }
        try {
            var outcome = result.getNow(null);
            if (outcome != null && outcome.startsWith(com.nobodiiiii.nexus.box.MappingControl.PREVIEW_LABEL))
                return new Notice("epoch_nexus.tuner.preview",outcome);
            if (resetSelection != null && draft != null && selectedDraft == draft) resetSelection.run();
            return new Notice("epoch_nexus.tuner.created", null);
        } catch (CompletionException | CancellationException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            if (cause instanceof CancellationException) return new Notice("epoch_nexus.tuner.cancelled", null);
            return new Notice("epoch_nexus.tuner.failed", cause.getMessage() == null ? cause.toString() : cause.getMessage());
        } finally {
            clear();
        }
    }

    void clear() {
        result = null;
        endpoint = null;
        draft = null;
    }
}
