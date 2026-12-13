package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;

import java.util.function.Predicate;

/** Observes vanilla input and marks the movement packet already queued by the local player. */
final class ZoneNativeInput {
    record Marker(long epoch, long sequence, boolean physical, ZonePlayerMotion motion) {
        void encode(FriendlyByteBuf buffer) {
            buffer.writeLong(epoch);
            buffer.writeLong(sequence);
            buffer.writeBoolean(physical);
            buffer.writeBoolean(motion != null);
            if (motion != null) writeMotion(buffer, motion);
        }

        static Marker decode(FriendlyByteBuf buffer) {
            return new Marker(buffer.readLong(), buffer.readLong(), buffer.readBoolean(), buffer.readBoolean() ? readMotion(buffer) : null);
        }
    }

    record Arrival(int playerId, long epoch, ZonePlayerMotion motion, boolean resume) {
        void encode(FriendlyByteBuf buffer) {
            buffer.writeVarInt(playerId);
            buffer.writeLong(epoch);
            buffer.writeBoolean(resume);
            writeMotion(buffer, motion);
        }

        static Arrival decode(FriendlyByteBuf buffer) {
            int playerId = buffer.readVarInt();
            long epoch = buffer.readLong();
            boolean resume = buffer.readBoolean();
            return new Arrival(playerId, epoch, readMotion(buffer), resume);
        }
    }

    private static void writeMotion(FriendlyByteBuf buffer, ZonePlayerMotion motion) {
        buffer.writeDouble(motion.vx).writeDouble(motion.vy).writeDouble(motion.vz);
        buffer.writeFloat(motion.fall).writeByte(motion.flags);
        buffer.writeUtf(motion.pose, 32);
    }

    private static ZonePlayerMotion readMotion(FriendlyByteBuf buffer) {
        double x = buffer.readDouble(), y = buffer.readDouble(), z = buffer.readDouble();
        float fall = buffer.readFloat();
        int flags = buffer.readUnsignedByte();
        return new ZonePlayerMotion(x, y, z, fall, buffer.readUtf(32), flags);
    }

    private static final ZoneHeldKeys heldKeys = new ZoneHeldKeys();
    private static long epoch = -1, sequence = -1;
    private static ZoneWindowHandoff.Held inherited;
    private static Options inheritedOptions;
    private static volatile long awaitingArrival = -1;
    private static Arrival arrival;
    private static boolean physical, focusedOwner, clearMining, mouseTracked;
    private static double mouseX, mouseY;
    private static volatile boolean crossingPending;

    static synchronized void arm(String scope, long playerEpoch, long lastInput) {
        epoch = playerEpoch;
        sequence = lastInput;
        physical = false;
        mouseTracked = false;
        crossingPending = false;
    }

    static synchronized void stop() {
        if (epoch > 0) clearMiningForHandoff();
        epoch = sequence = -1;
        physical = false;
        mouseTracked = false;
        crossingPending = false;
        awaitingArrival = -1;
        arrival = null;
    }

    static synchronized void reset() {
        stop();
        focusedOwner = false;
    }

    static synchronized void expectArrival(long playerEpoch) {
        awaitingArrival = playerEpoch;
        arrival = null;
    }

    static synchronized void cancelArrival() {
        awaitingArrival = -1;
        arrival = null;
    }

    static synchronized void receiveArrival(Minecraft client, Arrival next) {
        if (client.player == null || client.player.getId() != next.playerId()) return;
        if (next.resume()) {
            if (next.epoch() == awaitingArrival) arrival = next;
        } else if (next.epoch() == epoch && awaitingArrival < 1 && !WorldAccess.zoneObserver()) {
            ZonePlayerKinematics.restoreVelocity(client.player, next.motion());
        }
    }

    static boolean holdLocalTick() { return awaitingArrival > 0 || crossingPending; }

    static boolean waitingForArrival(long playerEpoch) { return awaitingArrival == playerEpoch; }

    static synchronized void clearHeld() {
        heldKeys.clear();
        if (inheritedOptions != null) {
            var bindings = ZoneHeldKeys.movement(inheritedOptions);
            for (int i = 0; i < bindings.size(); i++)
                if ((inherited.mask() & (1 << i)) != 0) ZoneHeldKeys.setDown(bindings.get(i), false);
        }
        inherited = null;
        inheritedOptions = null;
    }

    static synchronized void acceptHeld(ZoneWindowHandoff.Held held) { inherited = held; }

    static synchronized void preparePresentation(Minecraft client, long playerEpoch) {
        if (awaitingArrival == playerEpoch && epoch == playerEpoch && !WorldAccess.zoneObserver()
            && !WorldAccess.zoneBoundaryBlocked() && !Nexus.audioHeld() && !client.isPaused())
            applyArrival(client.player, client.options, true, false, ZoneHeldKeys::physicallyDown);
    }

    static synchronized boolean readyToPresent(long playerEpoch) {
        return epoch == playerEpoch && awaitingArrival < 1 && !WorldAccess.zoneObserver();
    }

    private static void advanceInherited(Minecraft client) {
        if (inherited == null) return;
        boolean first = inheritedOptions == null;
        var options = client.options;
        inheritedOptions = options;
        var scans = new java.util.ArrayList<>(inherited.scans());
        var bindings = ZoneHeldKeys.movement(options);
        int mask = inherited.mask();
        for (int i = 0; i < scans.size(); i++) {
            int scan = scans.get(i);
            if (scan == 0) continue;
            var binding = bindings.get(i);
            boolean down = ZoneInputRouter.movementDown(binding, scan);
            ZoneHeldKeys.setDown(binding, down);
            if (down) physical = true;
            else {
                scans.set(i, 0);
                mask &= ~(1 << i);
            }
        }
        if (first && mask != 0 && client.player != null) ZonePlayerKinematics.primeInput(client.player.input, options);
        inherited = mask == 0 ? null : new ZoneWindowHandoff.Held(mask, scans);
        if (inherited == null) inheritedOptions = null;
    }

    static synchronized void resetMouseTracking() { mouseTracked = false; }

    static synchronized void resetDeviceTransition() {
        clearHeld();
        physical = mouseTracked = false;
    }

    static synchronized void key(int key, int scan, int action) {
        ZoneHeldKeys.observe(scan, action);
        if (action == org.lwjgl.glfw.GLFW.GLFW_RELEASE) {
            heldKeys.release(InputConstants.getKey(key, scan));
            if (scan > 0) heldKeys.release(InputConstants.Type.SCANCODE.getOrCreate(scan));
        }
        edge();
    }

    static synchronized void mouse(int button, int action) {
        if (action == org.lwjgl.glfw.GLFW.GLFW_RELEASE)
            heldKeys.release(InputConstants.Type.MOUSE.getOrCreate(button));
        edge();
    }

    static void pending(boolean pending) { crossingPending = pending; }
    static boolean pending() { return holdLocalTick(); }
    static synchronized long playerEpoch() { return epoch; }
    static synchronized void clearMiningForHandoff() { clearMining = true; }

    static synchronized void edge() {
        if (epoch > 0 && !holdLocalTick() && hasInput(Minecraft.getInstance()) && !WorldAccess.zoneObserver())
            physical = true;
    }

    private static boolean hasInput(Minecraft client) {
        return client.isWindowActive() && !ZoneInputRouter.blocked() && ZoneLocalSession.ownsNativePlayer();
    }

    private static boolean movement(Input input) {
        return input != null && (input.up || input.down || input.left || input.right || input.jumping || input.shiftKeyDown);
    }

    static synchronized void update(Minecraft client, boolean held) {
        if (clearMining) {
            ZoneClientMining.clear(client);
            clearMining = false;
        }
        if (!WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null) {
            focusedOwner = false;
            clearHeld();
            return;
        }
        boolean owner = epoch > 0 && ZoneLocalSession.ownsNativePlayer() && !held && !crossingPending;
        boolean owns = owner && hasInput(client);
        // The teleport and motion are applied before the first presented frame, even while the old window has focus.
        applyArrival(client.player, client.options, owner && !client.isPaused(), owns && client.screen == null, ZoneHeldKeys::physicallyDown);
        if (!owns) {
            mouseTracked = false;
            if (focusedOwner || !owner || client.screen != null) clearHeld();
            if (focusedOwner) KeyMapping.releaseAll();
            if (client.mouseHandler.isMouseGrabbed() && (client.screen != null || !client.isWindowActive() || !ZoneLocalSession.live()))
                client.mouseHandler.releaseMouse();
        } else if (!focusedOwner && client.screen == null && client.player != null && client.isWindowActive()) {
            client.mouseHandler.grabMouse();
        }
        focusedOwner = owns;
        if (owns && client.screen == null && !client.isPaused()) {
            heldKeys.check(ZoneHeldKeys::physicallyDown);
            advanceInherited(client);
        } else if (heldKeys.active() || inheritedOptions != null) clearHeld();
    }

    static synchronized void applyArrival(LocalPlayer player, Options options, boolean ready, boolean gameplay,
                                          Predicate<InputConstants.Key> down) {
        if (!ready || arrival == null || arrival.epoch() != epoch || player == null || arrival.playerId() != player.getId()) return;
        if (gameplay) {
            heldKeys.begin(ZoneHeldKeys.gameplay(options), down);
            physical |= heldKeys.active();
        }
        ZonePlayerKinematics.restoreLocal(player, arrival.motion(), options);
        cancelArrival();
    }

    static synchronized void reconcileHeld(boolean gameplay, Predicate<InputConstants.Key> down) {
        if (gameplay) heldKeys.check(down);
        else clearHeld();
    }

    static synchronized void checkHeldContext(Minecraft client, boolean held) {
        if (!heldKeys.active() && inherited == null) return;
        boolean gameplay = !held && !crossingPending && epoch > 0 && !WorldAccess.zoneObserver() && client.screen == null
            && !client.isPaused() && hasInput(client);
        if (gameplay) {
            heldKeys.check(ZoneHeldKeys::physicallyDown);
            advanceInherited(client);
        } else if (inheritedOptions != null || heldKeys.active()) clearHeld();
    }

    static synchronized Marker sample(Minecraft client, boolean held) {
        if (epoch < 1 || client.player == null || client.getConnection() == null || client.screen != null || client.isPaused()
            || held || awaitingArrival > 0 || WorldAccess.zoneObserver() || !hasInput(client)) {
            physical = false;
            mouseTracked = false;
            return null;
        }
        boolean mouseMoved = false;
        if (client.mouseHandler.isMouseGrabbed() && ZoneInputRouter.turnAllowed()) {
            double x = client.mouseHandler.xpos(), y = client.mouseHandler.ypos();
            mouseMoved = mouseTracked && (x != mouseX || y != mouseY);
            mouseX = x;
            mouseY = y;
            mouseTracked = true;
        } else mouseTracked = false;
        long next = Math.addExact(Math.max(sequence, 0), 1);
        Marker marker = new Marker(epoch, sequence = next, !crossingPending && (physical || mouseMoved || movement(client.player.input)),
            crossingPending ? null : ZonePlayerKinematics.capture(client.player));
        physical = false;
        return marker;
    }

    private ZoneNativeInput() {}
}
