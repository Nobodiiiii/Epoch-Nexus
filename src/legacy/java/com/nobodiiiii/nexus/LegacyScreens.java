package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.runtime.LoopbackHub.Lease;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.Type;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Id;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Screen;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Event;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.*;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/** A screen is valid for exactly one peer lease, player epoch, loan, window ID and viewport generation. */
final class LegacyScreens {
    private static final class Packet {
        final Lease lease;
        final JsonObject data;
        Packet(Lease lease, JsonObject data) { this.lease = lease; this.data = data; }
    }

    private final LegacyRuntime runtime;
    private final Minecraft mc;
    private final ArrayBlockingQueue<Packet> inbox = new ArrayBlockingQueue<>(32);
    private volatile ZoneMenuRelay.Receiver receiver;
    private Lease lease;
    private LegacyScreenEvents events;
    private LegacyInteraction.Target loan;
    private Container nativeMenu;
    private GuiScreen nativeScreen;
    private Screen binding;
    private int revision, through;
    private long geometry, nextNotice;
    private LegacyRemoteScreen remote;

    LegacyScreens(LegacyRuntime runtime) { this.runtime = runtime; mc = runtime.mc; }

    void receive(Lease lease, JsonObject data, boolean input) {
        if (input || data.has("reject")) {
            ZoneMenuRelay.Receiver view = receiver;
            if (view == null) return;
            view.receive(lease,data,input);
        } else if (!inbox.offer(new Packet(lease,data))) {
            // Leave it unacknowledged. The owner continues advertising the current state.
            runtime.bridge().diagnostics.put("zoneUiInputError","远程菜单状态队列已满");
        }
        ZoneRenderSession.platform().wake();
    }

    void open(LegacyInteraction.Target incoming) {
        LegacyWorld server = runtime.server;
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        if (player == null || server == null || incoming != server.interactions.target() || incoming.closing || !WorldAccess.zoneObserver()) return;
        mc.displayGuiScreen(new GuiInventory(player));
    }

    private void dropView() {
        if (receiver != null) receiver.unavailable();
        receiver = null;
        if (events != null) events.detach();
        events = null;
        loan = null;
        nativeMenu = null;
        nativeScreen = null;
        nextNotice = 0;
    }

    void closed(LegacyInteraction.Target incoming) {
        if (loan != incoming) return;
        if (mc.currentScreen == nativeScreen) mc.displayGuiScreen(null);
        dropView();
    }

    void returned(UUID id) {
        if (remote != null && remote.binding.id().interaction().equals(id)) hide();
    }

    private void hide() {
        if (remote != null && mc.currentScreen == remote) {
            mc.displayGuiScreen(null);
            if (mc.currentScreen == null && runtime.frames.front() && ZoneLocalSession.ownsNativePlayer())
                runtime.resumeMovement();
        }
        remote = null;
    }

    private void reset() {
        if (loan != null) { loan.closing = true; closed(loan); }
        dropView();
        binding = null;
        hide();
        through = 0;
        lease = null;
    }
    void clear() { reset(); inbox.clear(); }

    int screen(boolean active) {
        if (active) return remote != null && mc.currentScreen == remote ? remote.binding.revision() : 0;
        return events != null && nativeScreen == mc.currentScreen ? revision : 0;
    }

    private static void send(Screen id, long stamp, boolean open, boolean ack) {
        JsonObject data = ZoneScreenWire.state(id,stamp,open);
        if (ack) data.addProperty("ack",true);
        ZoneLocalSession.sendPeer(Type.UI_STATE,id.id().session(),data);
    }

    private void state(ZoneFrameSync.Config config, LegacyInteraction interactions, boolean active, JsonObject data) {
        long epoch = data.get("epoch").getAsLong(), stamp = data.get("geometry").getAsLong();
        if (epoch != config.epoch() || stamp <= 0 || !data.has("interaction")) return;
        UUID id = UUID.fromString(data.get("interaction").getAsString());
        int rev = data.get("revision").getAsInt(), menu = data.get("menu").getAsInt();
        Screen value = new Screen(new Id(UUID.fromString(lease.session()),epoch,id),menu,rev);
        if (data.has("ack") && data.get("ack").getAsBoolean()) {
            if (nativeScreen == null && value.equals(binding)) binding = null;
            return;
        }
        if (!active) return;
        if (!data.get("open").getAsBoolean()) {
            through = Math.max(rev,through);
            if (remote != null && remote.binding.equals(value)) hide();
            send(value,stamp,false,true);
        } else if (stamp == config.uiEpoch() && rev > through && interactions.expects(id)
                && (remote == null || remote.binding.revision() < rev)) {
            ZoneHeldUse.screenOpened(id,menu);
            remote = new LegacyRemoteScreen(value,stamp,lease);
            mc.displayGuiScreen(remote);
        }
    }

    private void advertise(ZoneFrameSync.Config config, LegacyInteraction.Target incoming) {
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        GuiScreen screen = mc.currentScreen;
        Container container = incoming == null ? null : incoming.menu;
        int menu = container == null ? 0 : container.windowId;
        LegacyHeldUse use = incoming == null ? null : incoming.input;
        boolean clientView = container == null && use != null && use.bound() && use.hasScreen();
        boolean ready = incoming != null && incoming.epoch == config.epoch() && (container != null || clientView) && !incoming.closing
            && player != null && player.openContainer.windowId == menu && WorldAccess.zoneObserver() && config.gpu()
            && screen != null && !(screen instanceof GuiIngameMenu || screen instanceof GuiMainMenu || screen instanceof LegacyPanel);
        if (!ready) {
            if (loan != null) {
                if (incoming == loan && incoming.inventory) incoming.closing = true;
                dropView();
            }
        } else if (runtime.frames.sized() && (nativeScreen != screen || loan != incoming || geometry != config.uiEpoch()
                || nativeMenu != container || binding == null || binding.menu() != menu)) {
            if (clientView && !incoming.presentation.expect(0, null)) return;
            Screen next = new Screen(new Id(UUID.fromString(lease.session()),config.epoch(),incoming.id),menu,revision+1);
            ZoneMenuRelay.Receiver view = new ZoneMenuRelay.Receiver(lease,next,config.uiEpoch(),incoming.presentation,512);
            if (!incoming.presentation.present(menu, container,view)) return;
            if (clientView) use.shown();
            dropView();
            loan = incoming;
            nativeMenu = container;
            nativeScreen = screen;
            geometry = config.uiEpoch();
            binding = next;
            revision = next.revision();
            events = new LegacyScreenEvents(mc,nativeScreen);
            receiver = view;
        }
        if (binding != null && binding.id().epoch() == config.epoch() && System.nanoTime() >= nextNotice) {
            send(binding,geometry,nativeScreen != null,false);
            nextNotice = System.nanoTime() + 200_000_000L;
        }
    }

    void tick(LegacyWorld server) {
        ZoneFrameSync sync = ZoneRenderSession.frames();
        ZoneFrameSync.Config config = sync == null ? null : sync.config();
        Lease now = config == null ? null : sync.connectedLease();
        if (lease != now) { reset(); lease = now; }
        if (server == null || now == null || !now.session().equals(AutoRuntime.activeSessionId())) return;
        boolean active = sync.ownsAuthority(config);
        if (remote != null && (!active || remote.binding.id().epoch() != config.epoch())) hide();
        if (!active) advertise(config,server.interactions.target());
        for (int i=0; i<96; i++) {
            Packet packet = inbox.poll();
            if (packet == null) break;
            if (packet.lease != now) continue;
            try { state(config,server.interactions,active,packet.data); }
            catch (RuntimeException failed) {
                runtime.error("zoneUiInputError",failed);
            }
        }
        if (active) {
            if (remote != null) remote.relay.flushRefusal(sync,config);
            return;
        }
        ZoneMenuRelay.Receiver view = receiver;
        if (view == null) return;
        if (view.lease != now || !runtime.frames.sized() || geometry != config.uiEpoch()
                || binding.id().epoch() != config.epoch()) {
            view.unavailable();
            return;
        }
        for (int i=0; i<96; i++) {
            if (receiver!=view || nativeScreen!=mc.currentScreen || loan==null || loan.closing || loan.menu!=nativeMenu) {
                view.unavailable();
                break;
            }
            Event event = view.next();
            if (event == null) break;
            try {
                events.dispatch(event);
                runtime.bridge().diagnostics.put("zoneUiInputSequence",event.sequence());
            } catch (Exception failed) {
                view.reject(failed.toString());
                break;
            } finally { view.dispatched(); }
        }
    }
}
