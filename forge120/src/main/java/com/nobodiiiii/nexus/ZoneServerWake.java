package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundPongPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RunningOnDifferentThreadException;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/** Runs handoff commands only at the integrated server's outer tick safe points. */
public final class ZoneServerWake {
    @Retention(RetentionPolicy.RUNTIME)
    public @interface PacketFence {}

    private static final ZoneHandoffControl.SafePoint<MinecraftServer> TASKS = new ZoneHandoffControl.SafePoint<>();

    static boolean submit(MinecraftServer server, Runnable action) {
        return server != null && server.isRunning() && TASKS.enqueue(server, server.getRunningThread(), action);
    }

    static boolean submitHandoff(MinecraftServer server, Runnable action) {
        return server != null && server.isRunning() && TASKS.enqueueHandoff(server, server.getRunningThread(), action);
    }

    public static BooleanSupplier waitCondition(BooleanSupplier original, MinecraftServer server) {
        return server.isDedicatedServer() ? original
            : TASKS.condition(original, server, server.getRunningThread(), server::isRunning);
    }

    static void drain(MinecraftServer server) {
        if (!server.isDedicatedServer()) TASKS.drain(server, server.getRunningThread(), server::isRunning);
    }

    private record Admitted(ServerPlayer player, long epoch) {}
    private static final Map<Packet<?>, Admitted> ADMITTED = new IdentityHashMap<>();
    private static final int MAX_ADMITTED = 1024;

    static void stopped(MinecraftServer server) {
        TASKS.discard(server);
        synchronized (ADMITTED) {
            ADMITTED.values().removeIf(packet -> packet.player().getServer() == server);
        }
    }

    public static <T extends PacketListener> void receivePacket(Packet<T> packet, T listener) {
        if (!(listener instanceof ServerGamePacketListenerImpl play) || exempt(packet)) {
            packet.handle(listener);
            return;
        }
        var player = play.player;
        long epoch = ZoneObserverSession.packetEpoch(player);
        if (epoch < 0) {
            var menu = ZoneCrossInteraction.menuAdmission(player, packet);
            if (menu != null) submit(player.getServer(), () -> {
                ZoneCrossInteraction.handleMenu(player, menu, packet, () -> packet.handle(listener));
            });
            return;
        }
        // Native commands use the server task queue. Unknown mod payloads may schedule writes elsewhere.
        if (packet instanceof ServerboundCustomPayloadPacket) ZoneObserverSession.unorderedPacket(player);
        if (epoch == 0) {
            packet.handle(listener);
            return;
        }
        synchronized (ADMITTED) {
            if (ADMITTED.size() >= MAX_ADMITTED) return;
            ADMITTED.put(packet, new Admitted(player, epoch));
        }
        boolean scheduled = false;
        try {
            if (packet instanceof ServerboundUseItemOnPacket && player.getServer().isSameThread())
                ZoneInteractionLook.syncPlacementView(player);
            packet.handle(listener);
        } catch (RunningOnDifferentThreadException queued) {
            scheduled = true;
            throw queued;
        } finally {
            if (!scheduled) synchronized (ADMITTED) { ADMITTED.remove(packet); }
        }
    }

    public static <T extends PacketListener> void dispatchPacket(Packet<T> packet, T listener) {
        Admitted admitted;
        synchronized (ADMITTED) { admitted = ADMITTED.remove(packet); }
        if (listener instanceof ServerGamePacketListenerImpl play && !exempt(packet)) {
            long epoch = ZoneObserverSession.packetEpoch(play.player);
            if (epoch < 0 || admitted == null && epoch != 0
                || admitted != null && (admitted.player() != play.player || admitted.epoch() != epoch)) return;
            // Placement uses LivingEntity.yHeadRot, while the preceding native move updates yRot.
            if (epoch > 0 && packet instanceof ServerboundUseItemOnPacket) ZoneInteractionLook.syncPlacementView(play.player);
        }
        packet.handle(listener);
    }

    public static CompletableFuture<Void> submitChatCommand(MinecraftServer server, Runnable action,
                                                            Packet<?> packet, ServerGamePacketListenerImpl listener) {
        var player = listener.player;
        Admitted admission;
        synchronized (ADMITTED) { admission = ADMITTED.get(packet); }
        long epoch = admission != null && admission.player() == player ? admission.epoch() : 0;
        return server.submit(() -> {
            if (listener.player == player && ZoneObserverSession.packetEpoch(player) == epoch) action.run();
        });
    }

    private static boolean exempt(Packet<?> packet) {
        return packet instanceof ServerboundAcceptTeleportationPacket || packet instanceof ServerboundKeepAlivePacket
            || packet instanceof ServerboundPongPacket || packet instanceof ServerboundClientInformationPacket
            || packet instanceof ServerboundCustomPayloadPacket custom && custom.getIdentifier().toString().equals("epoch_nexus:handoff");
    }

    private ZoneServerWake() {}
}
