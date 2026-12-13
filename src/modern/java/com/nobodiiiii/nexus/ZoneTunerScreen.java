package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneTunerPlan;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Shared native widgets, with only construction and text drawing differing between Forge versions. */
abstract class ZoneTunerScreen extends Screen {
    private final ZoneBounds draft;
    private final ZoneTunerPlan plan;
    private ZoneUiRuntime.Endpoint endpoint;
    private Button versions, confirm, cancel;
    private boolean loading;
    private boolean releasing;
    private int ticks;
    private String error = "";

    ZoneTunerScreen(ZoneBounds bounds, boolean chunk, UUID existing, ChunkKey clicked) {
        super(NexusScreen.text(chunk ? "item.epoch_nexus.chunk_tuner" : "item.epoch_nexus.zone_tuner"));
        draft = bounds;
        plan = new ZoneTunerPlan(bounds, chunk, existing, clicked);
    }

    abstract Button button(int x, int y, int w, Component label, Button.OnPress press);

    @Override protected void init() {
        int w = Math.min(240, width - 24), x = (width - w) / 2, y = height / 2 - 13;
        versions = addRenderableWidget(button(x, y, w, title, b -> { plan.cycle(); updateButtons(); }));
        confirm = addRenderableWidget(button(x, y + 27, w, title, b -> submit()));
        cancel = addRenderableWidget(button(x, y + 51, w, NexusScreen.text("gui.cancel"), b -> onClose()));
        updateButtons();
        ticks = 0;
    }

    @Override public boolean isPauseScreen() { return false; }

    private void updateButtons() {
        var selected = plan.displayed();
        var label = selected == null ? NexusScreen.text("epoch_nexus.gui.no_target")
            : NexusScreen.text(plan.selected() != null && !plan.releasing() ? "epoch_nexus.tuner.selected" : "epoch_nexus.tuner.version",
                selected.version(), selected.id());
        versions.setMessage(NexusScreen.literal(font.plainSubstrByWidth(label.getString(), versions.getWidth() - 12)));
        versions.active = !releasing && plan.canCycle();
        confirm.setMessage(NexusScreen.text(plan.releasing() ? "epoch_nexus.tuner.release" : "epoch_nexus.tuner.confirm"));
        confirm.active = !releasing && endpoint != null && plan.action() != null;
        cancel.active = !releasing;
    }

    @Override public void tick() {
        if (!ZoneUiRuntime.eligibility(minecraft).isEmpty()) { onClose(); return; }
        if (releasing || loading || ticks++ % 16 != 0) return;
        var game = minecraft.gameDirectory.toPath();
        var captured = ZoneUiRuntime.Endpoint.capture(game, minecraft.player.getUUID());
        loading = true;
        CompletableFuture.supplyAsync(() -> {
            try { return ZoneUiRuntime.view(game, captured); }
            catch (Exception failure) { throw new CompletionException(failure); }
        }).whenComplete((view, failure) -> minecraft.execute(() -> {
            loading = false;
            if (minecraft.screen != this || releasing) return;
            if (failure != null) {
                endpoint = null;
                error = detail(failure);
            } else {
                if (endpoint == null) error = "";
                endpoint = captured;
                plan.update(view);
            }
            updateButtons();
        }));
    }

    private void submit() {
        var action = plan.action();
        if (minecraft.screen != this || releasing || endpoint == null || action == null || !ZoneUiRuntime.eligibility(minecraft).isEmpty()) return;
        var current = ZoneUiRuntime.Endpoint.capture(minecraft.gameDirectory.toPath(), minecraft.player.getUUID());
        if (!endpoint.equals(current)) { onClose(); return; }
        if (action.createsZone()) {
            ZoneTunerClient.creation.start(current, action, draft, this::onClose);
            return;
        }
        releasing = true;
        error = "";
        updateButtons();
        ZoneUiRuntime.submit(current, action).whenComplete((message, failure) -> minecraft.execute(() -> {
            if (minecraft.screen != this) return;
            if (failure == null) { onClose(); return; }
            releasing = false;
            error = detail(failure);
            ticks = 0;
            updateButtons();
        }));
    }

    private static String detail(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure.getMessage() == null ? failure.toString() : failure.getMessage();
    }

    interface CenteredText { void draw(String message, int y, int color); }

    final void labels(CenteredText text) {
        int y = height / 2;
        text.draw(title.getString(), y - 66, 0xffffff);
        var at = plan.chunk();
        var area = at != null ? NexusScreen.text("epoch_nexus.gui.coordinates", at.x, at.z)
            : NexusScreen.text("epoch_nexus.tuner.area", draft.minX, draft.minY, draft.minZ, draft.maxX - 1, draft.maxY - 1, draft.maxZ - 1);
        text.draw(area.getString(), y - 48, 0xdddddd);
        String hint = releasing ? "epoch_nexus.gui.pending" : !error.isEmpty() ? error : plan.problem();
        if (hint.isBlank()) hint = plan.releasing() ? "epoch_nexus.tuner.release_note" : "epoch_nexus.tuner.choose";
        text.draw(font.plainSubstrByWidth(NexusScreen.text(hint).getString(), width - 16), y - 30,
            error.isEmpty() ? 0xffffff : 0xff7777);
    }
}
