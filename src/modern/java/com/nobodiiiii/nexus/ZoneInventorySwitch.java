package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One native inventory at a time. The observer's actual screen uses the existing remote UI lane. */
final class ZoneInventorySwitch {
    private record Pending(Screen screen, Button button, CompletableFuture<?> connecting, long deadline, DirectUse use, InventoryTarget version) {}
    private record DirectUse(LocalPlayer player, BlockHitResult hit, InteractionHand hand, int slot, ItemStack held) {
        boolean matches(Minecraft client) {
            return client.player == player && client.screen == null && !player.isSpectator()
                && player.getInventory().selected == slot && ItemStack.matches(held, player.getItemInHand(hand))
                && client.hitResult instanceof BlockHitResult current && current.getType() == HitResult.Type.BLOCK
                && current.getBlockPos().equals(hit.getBlockPos()) && current.getDirection() == hit.getDirection();
        }
    }
    private static InventoryTarget target() {
        var targets = ZoneLocalSession.inventoryTargets();
        return targets.size() == 1 ? targets.get(0) : null;
    }

    private static Pending pending;
    private static long waitingForFrames, nextDirect;
    private static ZonePlayGate.Id selected, reopen;
    private static UUID shown;
    private static Screen autoOpen;
    private static volatile long openInventoryEpoch = -1;

    static void openAfterSwitch(long epoch) { openInventoryEpoch = epoch; }

    private static boolean legacyColumns() {
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        return current != null && !current.bounds().isBlockBox();
    }

    private static boolean inventory(Screen screen) {
        return screen instanceof InventoryScreen || screen instanceof CreativeModeInventoryScreen;
    }

    private static boolean available(boolean columns) {
        return columns ? Features.LEGACY_INVENTORY : ZonePlayerSwitch.available();
    }

    static void attach(Screen screen, Consumer<GuiEventListener> add) {
        if (!inventory(screen)) return;
        var client = Minecraft.getInstance();
        var server = client.getSingleplayerServer();
        if (client.screen != screen || server == null || server.isPublished() || client.level == null || client.level.dimension() != Level.OVERWORLD
            || client.player == null || WorldAccess.zoneObserver() && !ZoneCrossInteraction.inventoryProxy()) return;
        boolean columns = legacyColumns();
        if (!available(columns)) return;
        var container = (AbstractContainerScreen<?>) screen;
        for (var tab : InventoryTab.entries()) {
            var version = tab.target();
            var button = new InventoryTabButton(container, tab, b -> select(client, screen, b, version));
            add.accept(button);
            if (pending != null && pending.screen == screen && pending.version.equals(version)) {
                pending = new Pending(screen, button, pending.connecting, pending.deadline, null, version);
                busy(button);
            }
        }
        if (columns && pending == null && remoteSelected() && !WorldAccess.zoneObserver()) autoOpen = screen;
    }

    private static void busy(Button button) {
        button.active = false;
        button.setMessage(NexusScreen.text("epoch_nexus.inventory.wait"));
    }

    private static boolean free(Minecraft client) {
        return client.player != null && client.player.containerMenu.getCarried().isEmpty()
            && client.player.inventoryMenu.getCraftSlots().isEmpty();
    }

    static void select(Minecraft client, Screen screen, Button button, InventoryTarget version) {
        if (client.screen != screen || pending != null) return;
        if (!free(client)) { notify(client, "busy"); return; }
        if (ZoneCrossInteraction.inventoryProxy()) {
            ZoneCrossInteraction.returnInventory();
            screen.onClose();
            return;
        }
        if (!ZoneLocalSession.ownsNativePlayer() || ZoneInputRouter.blocked() || !available(legacyColumns())) return;
        var activeBox = ZoneLocalSession.activeBoxOwner();
        if (activeBox != null) {
            var server = client.getSingleplayerServer();
            if (server == null || !version.equals(target()) || !ready() && !ZoneLocalSession.saving()) {
                notify(client, "offline");
                return;
            }
            beginPlayerSwitch(client, screen, button, activeBox, true);
            return;
        }
        if (button != null) busy(button);
        connect(client, screen, button, null, version);
    }

    private static void beginPlayerSwitch(Minecraft client, Screen screen, Button button, ZoneSessionState.State activeBox,
                                          boolean openInventory) {
        var server = client.getSingleplayerServer();
        var player = client.player;
        if (server == null || player == null) { notify(client, "offline"); return; }
        var request = new ZonePlayerSwitch(activeBox, openInventory);
        var id = player.getUUID();
        if (button != null) button.active = false;
        if (screen != null && client.screen == screen) screen.onClose();
        notify(client, "player_wait");
        server.submit(() -> ZoneObserverSession.switchPlayer(server.getPlayerList().getPlayer(id), request))
            .whenComplete((accepted, error) -> client.execute(() -> {
                if (client.player == player && (error != null || !accepted)) notify(client, "player_changed");
            }));
    }

    /** An unavailable stack can outlive the session that supplied it. Recheck both hand and hit before resuming. */
    static boolean direct(Minecraft client) {
        if (!Features.ITEM_CONNECT) return false;
        var player = client.player;
        if (player == null || player.isSpectator() || !ZoneLocalSession.ownsNativePlayer()
            || !ZoneUiRuntime.eligibility(client).isEmpty()
            || !(client.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return false;
        var hand = ZoneCrossInteraction.placementHand(player, false);
        if (hand == null) return false;
        if (pending == null && System.nanoTime() >= nextDirect) {
            var version = target();
            if (version == null) {
                notify(client, "select");
                nextDirect = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                return true;
            }
            notify(client, "aim", version.caption());
            connect(client, null, null, new DirectUse(player, hit, hand, player.getInventory().selected, player.getItemInHand(hand).copy()), version);
        }
        return true;
    }

    private static void connect(Minecraft client, Screen screen, Button button, DirectUse use, InventoryTarget version) {
        if (!AutoRuntime.managed()) ZoneLocalSession.startMain();
        var host = ZoneLocalSession.main();
        var anchor = client.player.blockPosition();
        var connecting = host == null ? CompletableFuture.completedFuture(null) : host.inventorySession(version, anchor.getX(), anchor.getY(), anchor.getZ());
        waitingForFrames = 0;
        pending = new Pending(screen, button, connecting, System.nanoTime() + TimeUnit.MINUTES.toNanos(3), use, version);
    }

    static boolean remoteSelected() {
        var selection = selected;
        return Features.LEGACY_INVENTORY && selection != null && legacyColumns() && selection.epoch() == ZoneNativeInput.playerEpoch()
            && selection.session().toString().equals(AutoRuntime.activeSessionId()) && ZoneLocalSession.ownsNativePlayer();
    }

    static void returned(ZonePlayGate.Id id, boolean back, boolean opened) {
        if (id == null || !id.session().toString().equals(AutoRuntime.activeSessionId()) || id.epoch() != ZoneNativeInput.playerEpoch()) return;
        selected = opened && !back ? id : null;
        reopen = back ? id : null;
        if (!opened) notify(Minecraft.getInstance(), "offline");
        else if (!back) {
            var session = ZoneLocalSession.state();
            var state = session == null ? null : session.current();
            if (state != null && !state.bounds().isBlockBox()) legacyLayout(Minecraft.getInstance());
            else {
                var current = target();
                if (current != null) notify(Minecraft.getInstance(), "active", current.caption());
            }
        }
    }

    static void tick(Minecraft client) {
        if (client.player == null || client.level == null || client.level.dimension() != Level.OVERWORLD) {
            selected = reopen = null;
            nextDirect = 0;
            shown = null;
            pending = null;
            autoOpen = null;
            openInventoryEpoch = -1;
            return;
        }
        var visitor = ZoneCrossInteraction.inventoryView();
        if (visitor != null) {
            if (shown == null && client.gameMode != null && client.gameMode.getPlayerMode() == visitor.mode()
                && client.screen == null && client.getOverlay() == null) {
                shown = visitor.id();
                client.setScreen(new InventoryScreen(client.player));
                if (!inventory(client.screen)) ZoneCrossInteraction.inventoryClosed(shown);
            } else if (visitor.id().equals(shown) && client.screen == null) ZoneCrossInteraction.inventoryClosed(shown);
            return;
        }
        if (shown != null) {
            if (WorldAccess.zoneObserver() && inventory(client.screen)) client.setScreen(null);
            shown = null;
        }
        if (selected != null && !remoteSelected()) selected = null;
        if (reopen != null && !ZoneInputRouter.blocked()) {
            var local = reopen;
            reopen = null;
            if (client.screen == null && local.session().toString().equals(AutoRuntime.activeSessionId())
                && local.epoch() == ZoneNativeInput.playerEpoch() && ZoneLocalSession.ownsNativePlayer()) {
                client.setScreen(new InventoryScreen(client.player));
                notify(client, "local", Nexus.VERSION);
            }
        }
        if (autoOpen != null && !ZoneInputRouter.blocked()) {
            var candidate = autoOpen;
            autoOpen = null;
            if (candidate == client.screen && remoteSelected() && ready() && free(client)) {
                candidate.onClose();
                ZoneCrossInteraction.openInventory(client);
            }
        }
        long openEpoch = openInventoryEpoch;
        if (openEpoch > 0) {
            long currentEpoch = ZoneNativeInput.playerEpoch();
            if (WorldAccess.zoneObserver() || currentEpoch > openEpoch) {
                openInventoryEpoch = -1;
            } else if (currentEpoch == openEpoch && ZoneLocalSession.ownsNativePlayer()
                && !ZoneInputRouter.blocked() && !ZoneNativeInput.pending()
                && client.screen == null && client.getOverlay() == null) {
                openInventoryEpoch = -1;
                client.setScreen(new InventoryScreen(client.player));
            }
        }
        var waiting = pending;
        if (waiting == null) return;
        if (client.screen != waiting.screen || waiting.use != null && !waiting.use.matches(client)) {
            pending = null;
            return;
        }
        long now = System.nanoTime();
        if (!waiting.connecting.isDone() && now < waiting.deadline) return;
        if (waiting.connecting.isDone() && !waiting.connecting.isCompletedExceptionally() && !ready()) {
            if (waitingForFrames == 0) waitingForFrames = now + TimeUnit.SECONDS.toNanos(12);
            if (now < waitingForFrames) return;
        }
        pending = null;
        if (waiting.button != null) {
            waiting.button.active = true;
            waiting.button.setMessage(NexusScreen.text(InventoryTab.TOOLTIP, waiting.version.caption()));
        } else if (waiting.use != null) nextDirect = now + TimeUnit.SECONDS.toNanos(2);
        if (!waiting.connecting.isDone()) { notify(client, "offline"); return; }
        try { waiting.connecting.join(); }
        catch (CompletionException failed) { notify(client, "failed", failed.getCause().getMessage()); return; }
        catch (java.util.concurrent.CancellationException cancelled) { notify(client, "offline"); return; }
        if (!ready()) { notify(client, "offline"); return; }
        if (!free(client)) { notify(client, "busy"); return; }
        if (waiting.use != null) {
            if (!ZoneInputRouter.blocked()) ZoneCrossInteraction.resumePlacement(client);
            return;
        }
        var activeBox = ZoneLocalSession.activeBoxOwner();
        if (activeBox != null) {
            if (!Features.HANDOFF_MANUAL) return;
            beginPlayerSwitch(client, waiting.screen, waiting.button, activeBox, true);
            return;
        }
        if (!Features.LEGACY_INVENTORY) return;
        waiting.screen.onClose();
        ZoneCrossInteraction.openInventory(client);
    }

    private static boolean ready() {
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        return current != null && ZoneLocalSession.presentation().presentationReady() && session.ownsAuthority(current)
            && !WorldAccess.zoneBoundaryBlocked() && current.epoch() == ZoneNativeInput.playerEpoch()
            && ZoneLocalSession.interactions();
    }

    static void legacyLayout(Minecraft client) { notify(client, "columns"); }
    static void privatePlot(Minecraft client) { notify(client, "private_plot"); }

    private static void notify(Minecraft client, String name, Object... args) {
        if (client.player != null) client.player.displayClientMessage(NexusScreen.text("epoch_nexus.inventory." + name, args), true);
    }

    private ZoneInventorySwitch() {}
}
