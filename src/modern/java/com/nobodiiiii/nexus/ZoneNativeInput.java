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
    private static final ZoneWindowHandoff.Movement<KeyMapping> movementKeys =
        new ZoneWindowHandoff.Movement<>(ZoneInputRouter::movementDown, ZoneHeldKeys::setDown);
    private static volatile long awaitingArrival = -1;
    private static long restoreFovEpoch = -1;
    private static Arrival arrival;
    private static boolean physical, focusedOwner, clearMining, mouseTracked;
    private static double mouseX, mouseY;
    private static volatile boolean crossingPending, awaitingFocus;

    static synchronized void arm(String scope, long playerEpoch, long lastInput) {
        epoch = playerEpoch;
        awaitingFocus = false;
        restoreFovEpoch = -1;
        sequence = lastInput;
        physical = false;
        mouseTracked = false;
        crossingPending = false;
    }

    static synchronized void stop() {
        if (epoch > 0) clearMiningForHandoff();
        epoch = sequence = -1;
        awaitingFocus = false;
        restoreFovEpoch = -1;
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

    static boolean holdLocalTick() { return ZoneEntry.waiting() || awaitingArrival > 0 || crossingPending || awaitingFocus; }

    static boolean waitingForArrival(long playerEpoch) { return awaitingArrival == playerEpoch; }

    static synchronized void clearHeld() {
        heldKeys.clear();
        movementKeys.clear();
        inherited = null;
    }

    static synchronized void acceptHeld(ZoneWindowHandoff.Held held) {
        inherited = held;
        awaitingFocus = false;
    }

    static synchronized boolean preparePresentation(Minecraft client, long playerEpoch) {
        if (awaitingArrival == playerEpoch && epoch == playerEpoch && !WorldAccess.zoneObserver()
            && !WorldAccess.zoneBoundaryBlocked() && !Nexus.audioHeld() && !client.isPaused())
            applyArrival(client.player, client.options, true, false, ZoneHeldKeys::localDown);
        // Arrival can run here or at tick START. Seed the renderer once, before either world uses this view.
        if (restoreFovEpoch != playerEpoch || client.player == null || !restored(playerEpoch)) return false;
        restoreFovEpoch = -1;
        return true;
    }

    static synchronized boolean readyToPresent(long playerEpoch) {
        return restoreFovEpoch != playerEpoch && restored(playerEpoch);
    }

    private static boolean restored(long playerEpoch) {
        return epoch == playerEpoch && awaitingArrival < 1 && !WorldAccess.zoneObserver();
    }

    private static void advanceInherited(Minecraft client) {
        if (inherited != null) {
            movementKeys.begin(inherited, ZoneHeldKeys.movement(client.options));
            inherited = null;
            if (movementKeys.active() && client.player != null)
                ZonePlayerKinematics.primeInput(client.player.input, client.options);
        } else if (movementKeys.active()) movementKeys.check();
        physical |= movementKeys.active();
    }

    static synchronized void resetMouseTracking() { mouseTracked = false; }

    static synchronized void resetDeviceTransition() {
        clearHeld();
        physical = mouseTracked = false;
    }

    static synchronized void resumeMovement(Minecraft client) {
        if (epoch < 1 || holdLocalTick() || !hasInput(client) || !ZoneInputRouter.playFocused(client)) return;
        heldKeys.begin(ZoneHeldKeys.movement(client.options), key ->
            ZoneInputRouter.movementKey(client.options, key) && ZoneHeldKeys.physicallyDown(key));
        ZonePlayerKinematics.primeInput(client.player.input, client.options);
        physical |= heldKeys.active();
    }

    static synchronized void key(int key, int scan, int action) {
        ZoneHeldKeys.observe(scan, action);
        if (action == org.lwjgl.glfw.GLFW.GLFW_RELEASE) {
            if (scan > 0) movementKeys.release(scan);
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
    static synchronized long switchInput(long expected) {
        if (epoch != expected || crossingPending || awaitingArrival > 0 || awaitingFocus) return -1;
        return sequence = Math.addExact(Math.max(sequence, 0), 1);
    }
    static synchronized void clearMiningForHandoff() { clearMining = true; }

    static synchronized void edge() {
        if (epoch > 0 && !holdLocalTick() && hasInput(Minecraft.getInstance()) && !WorldAccess.zoneObserver())
            physical = true;
    }

    private static boolean hasInput(Minecraft client) {
        return client.isWindowActive() && ZoneInputRouter.movementAllowed() && ZoneLocalSession.ownsNativePlayer();
    }

    private static boolean movement(Input input) {
        return input != null && (input.up || input.down || input.left || input.right || input.jumping || input.shiftKeyDown);
    }

    static synchronized void update(Minecraft client, boolean held) {
        if (awaitingFocus && !ZoneFramePresenter.receivingHandoff()) awaitingFocus = false;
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
        applyArrival(client.player, client.options, owner && !client.isPaused(), owns && client.screen == null, ZoneHeldKeys::localDown);
        if (!owns) {
            mouseTracked = false;
            if (focusedOwner || !owner || client.screen != null) clearHeld();
            if (focusedOwner) KeyMapping.releaseAll();
            if (client.mouseHandler.isMouseGrabbed() && (client.screen != null || !client.isWindowActive() || !ZoneLocalSession.live()))
                client.mouseHandler.releaseMouse();
        } else if (!focusedOwner && client.screen == null && client.player != null && client.isWindowActive()
                && !client.mouseHandler.isMouseGrabbed()) {
            client.mouseHandler.grabMouse();
        }
        focusedOwner = owns;
        if (owns && client.screen == null && !client.isPaused()) {
            heldKeys.check(ZoneHeldKeys::physicallyDown);
            advanceInherited(client);
        } else if (heldKeys.active() || movementKeys.active()) clearHeld();
    }

    static synchronized void applyArrival(LocalPlayer player, Options options, boolean ready, boolean gameplay,
                                          Predicate<InputConstants.Key> down) {
        if (!ready || arrival == null || arrival.epoch() != epoch || player == null || arrival.playerId() != player.getId()) return;
        if (gameplay) {
            heldKeys.begin(ZoneHeldKeys.gameplay(options), down);
            physical |= heldKeys.active();
        }
        ZonePlayerKinematics.restoreLocal(player, arrival.motion(), options);
        // A background KeyboardInput.tick with no keys would cancel sprint and damp the
        // restored velocity before the first interactive frame. Rendering can already run.
        awaitingFocus = !gameplay && ZoneFramePresenter.receivingHandoff();
        restoreFovEpoch = epoch;
        cancelArrival();
    }

    static synchronized void reconcileHeld(boolean gameplay, Predicate<InputConstants.Key> down) {
        if (gameplay) heldKeys.check(down);
        else clearHeld();
    }

    static synchronized void checkHeldContext(Minecraft client, boolean held) {
        if (!heldKeys.active() && !movementKeys.active() && inherited == null) return;
        boolean gameplay = !held && !crossingPending && epoch > 0 && !WorldAccess.zoneObserver() && client.screen == null
            && !client.isPaused() && hasInput(client);
        if (gameplay) {
            heldKeys.check(ZoneHeldKeys::physicallyDown);
            advanceInherited(client);
        } else if (movementKeys.active() || heldKeys.active()) clearHeld();
    }

    static synchronized Marker sample(Minecraft client, boolean held) {
        if (epoch < 1 || client.player == null || client.getConnection() == null || client.screen != null || client.isPaused()
            || held || awaitingArrival > 0 || awaitingFocus || WorldAccess.zoneObserver() || !hasInput(client)) {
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
