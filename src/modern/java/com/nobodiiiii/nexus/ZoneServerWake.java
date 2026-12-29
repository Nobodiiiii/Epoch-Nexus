package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RunningOnDifferentThreadException;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Runs handoff commands only at the integrated server's outer tick safe points. */
public final class ZoneServerWake {
    @Retention(RetentionPolicy.RUNTIME)
    public @interface PacketFence {}

    @Retention(RetentionPolicy.RUNTIME)
    public @interface MenuSendFence {}

    @Retention(RetentionPolicy.RUNTIME)
    public @interface UseWriteFence {}

    private static final ZoneHandoffControl.SafePoint<MinecraftServer> TASKS = new ZoneHandoffControl.SafePoint<>();

    static boolean submit(MinecraftServer server, Runnable action) {
        if (server == null || !server.isRunning()) return false;
        // Safe-point callbacks bypass MinecraftServer.doRunTask. Give each the same
        // native block-call lifetime, including when a queued packet is discarded.
        return TASKS.enqueue(server, server.getRunningThread(), new ZoneHandoffControl.SafePoint.Cancellable() {
            @Override public void run() { ModernTerrain.runTask(action); }
            @Override public void discard() {
                if (action instanceof ZoneHandoffControl.SafePoint.Cancellable packet) packet.discard();
            }
        });
    }

    static boolean submitHandoff(MinecraftServer server, Runnable action) {
        return server != null && server.isRunning() && TASKS.enqueueHandoff(server, server.getRunningThread(), action);
    }

    public static BooleanSupplier waitCondition(BooleanSupplier original, MinecraftServer server) {
        if (server.isDedicatedServer()) return original;
        var condition=TASKS.condition(original, server, server.getRunningThread(), server::isRunning);
        return () -> { ZoneWorld.safePoint(); return condition.getAsBoolean(); };
    }

    static void drain(MinecraftServer server) {
        if (!server.isDedicatedServer()) TASKS.drain(server, server.getRunningThread(), server::isRunning);
    }

    private record Admitted(ServerPlayer player, long epoch) {}
    private static final Map<Packet<?>, Admitted> ADMITTED = new IdentityHashMap<>();
    private static final int MAX_ADMITTED = 1024;

    // Bind the real packet before Netty queues it. On a serializing local
    // connection the adapter transfers the binding at the native codec.
    private record MenuInput(Connection connection, ZoneCrossInteraction.MenuAdmission ticket) {}
    private static final ThreadLocal<MenuInput> INPUT = new ThreadLocal<>();
    private static final Map<Packet<?>, ZoneCrossInteraction.MenuAdmission> SENT =
        new com.google.common.collect.MapMaker().weakKeys().makeMap();

    static void menuInput(Connection connection, ZoneCrossInteraction.MenuAdmission ticket, Runnable dispatch) {
        if (ticket == null || !connection.isMemoryConnection()) {
            dispatch.run();
            return;
        }
        ModernPlatform.bindMenuSender(connection);
        var previous = INPUT.get();
        INPUT.set(new MenuInput(connection, ticket));
        try { dispatch.run(); }
        finally { if (previous == null) INPUT.remove(); else INPUT.set(previous); }
    }

    public static void sent(Connection connection, Packet<?> packet) {
        var input = INPUT.get();
        if (input != null && input.ticket.issued()==null && input.connection == connection && !movement(packet) && !exempt(packet))
            SENT.put(packet, input.ticket);
    }

    // A packet object can be sent more than once. Carry each use with its actual event-loop write.
    private record Write(MenuInput input, Packet<?> packet) {}
    private static final ThreadLocal<Write> WRITE=new ThreadLocal<>();
    public static Runnable bindWrite(Runnable write,Connection connection,Packet<?> packet) {
        var input=INPUT.get();
        if (input==null || input.connection!=connection || input.ticket.issued()==null) return write;
        return () -> {
            var previous=WRITE.get();
            WRITE.set(new Write(input,packet));
            try { write.run(); }
            finally { if (previous==null) WRITE.remove(); else WRITE.set(previous); }
        };
    }
    static ZoneCrossInteraction.MenuAdmission writing(io.netty.channel.Channel channel,Packet<?> packet) {
        var write=WRITE.get();
        var input=write==null ? INPUT.get() : write.packet==packet ? write.input : null;
        if (input==null || input.ticket.issued()==null || input.connection.channel()!=channel || exempt(packet)) return null;
        return ModernPlatform.custom(packet) || packet instanceof ServerboundUseItemOnPacket
            || packet instanceof net.minecraft.network.protocol.game.ServerboundUseItemPacket ? input.ticket : null;
    }

    static boolean commandFence(Class<?> packetType) {
        for (var method : ServerGamePacketListenerImpl.class.getDeclaredMethods())
            if (method.isAnnotationPresent(PacketFence.class) && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == packetType) return true;
        return false;
    }

    /** Called on the server thread after crossingPending has closed new admissions. */
    static boolean drained(ServerPlayer player) {
        var server = player.getServer();
        if (server == null || !server.isSameThread() || server.getPendingTasksCount() != 0 || TASKS.hasPending(server)) return false;
        synchronized (ADMITTED) {
            for (var entry : ADMITTED.values()) if (entry.player() == player) return false;
            return true;
        }
    }

    static void stopped(MinecraftServer server) {
        TASKS.discard(server);
        SENT.clear();
        synchronized (ADMITTED) {
            ADMITTED.values().removeIf(packet -> packet.player().getServer() == server);
        }
    }

    public static <T extends PacketListener> void receivePacket(Packet<T> packet, T listener) {
        if (!(listener instanceof ServerGamePacketListenerImpl play) || exempt(packet)) {
            // Includes intentional teleports. Count the native packet once,
            // before it can enqueue a second dispatch on the game thread.
            if (packet instanceof ClientboundPlayerPositionPacket && ZoneWorld.hasPlayerTerrain())
                Count.WORLD_POSITION_PACKET.hit();
            packet.handle(listener);
            return;
        }
        var player = play.player;
        var origin = takeOrigin(packet);
        if (origin != null) {
            // Never reclassify late input as a command by a newly promoted player.
            submitMenu(play, packet, origin, () -> packet.handle(listener));
            return;
        }
        if (ZoneObserverSession.packetEpoch(player, movement(packet)) == 0) {
            packet.handle(listener);
            return;
        }
        long epoch;
        // Admission and the final drain check must see the same pending set.
        // Never invoke a packet handler or a server queue under this lock.
        synchronized (ADMITTED) {
            epoch = ZoneObserverSession.packetEpoch(player, movement(packet));
            if (epoch > 0) {
                if (ModernPlatform.custom(packet)) ZoneObserverSession.unorderedPacket(player);
                if (ADMITTED.size() >= MAX_ADMITTED) {
                    ZoneObserverSession.unorderedPacket(player);
                    discardMenuPacket(packet);
                    return;
                }
                ADMITTED.put(packet, new Admitted(player, epoch));
            }
        }
        if (epoch < 0) {
            submitMenu(play, packet, ZoneCrossInteraction.menuAdmission(player, packet), () -> packet.handle(listener));
            return;
        }
        if (epoch == 0) {
            packet.handle(listener);
            return;
        }
        boolean scheduled = false;
        try {
            if (packet instanceof ServerboundUseItemOnPacket && player.getServer().isSameThread())
                ZoneInteractionLook.syncPlacementView(player);
            packet.handle(listener);
            if (movement(packet) && player.getServer() != null && player.getServer().isSameThread())
                ZoneObserverSession.movementDispatched(player, epoch);
        } catch (RunningOnDifferentThreadException queued) {
            scheduled = true;
            throw queued;
        } finally {
            if (!scheduled) synchronized (ADMITTED) { ADMITTED.remove(packet); }
        }
    }

    static ZoneCrossInteraction.MenuAdmission takeOrigin(Packet<?> packet) {
        return SENT.isEmpty() ? null : SENT.remove(packet);
    }

    static void decoded(Packet<?> packet, ZoneCrossInteraction.MenuAdmission ticket) {
        SENT.put(packet, ticket);
    }

    private static void submitMenu(ServerGamePacketListenerImpl play, Packet<?> packet,
                                   ZoneCrossInteraction.MenuAdmission menu, Runnable dispatch) {
        var player = play.player;
        if (menu == null) {
            discardMenuPacket(packet);
            return;
        }
        var task = new ZoneHandoffControl.SafePoint.Cancellable() {
            private boolean dispatched;
            @Override public void run() {
                try {
                    if (play.player == player && player.connection == play)
                        ZoneCrossInteraction.handleMenu(player, menu, packet, () -> {
                            dispatched = true;
                            dispatch.run();
                            if (menu.menu() != null) Count.BLOCK_MENU_INPUT.hit();
                        });
                } finally { if (!dispatched) discard(); }
            }
            @Override public void discard() {
                if (menu.menu() != null) Count.BLOCK_MENU_REJECTED.hit();
                discardMenuPacket(packet);
            }
        };
        var issued=menu.issued();
        if (issued!=null ? !issued.submit(task) : !submit(player.getServer(),task)) task.discard();
    }

    static void discardMenuPacket(Packet<?> packet) {
        ModernPlatform.discard(packet);
    }

    public static <T extends PacketListener> void dispatchPacket(Packet<T> packet, T listener) {
        Admitted admitted;
        synchronized (ADMITTED) { admitted = ADMITTED.get(packet); }
        try {
            if (listener instanceof ServerGamePacketListenerImpl play && !exempt(packet)) {
                long epoch = ZoneObserverSession.packetEpoch(play.player, movement(packet));
                if (epoch < 0 || admitted == null && epoch != 0
                    || admitted != null && (admitted.player() != play.player || admitted.epoch() != epoch)) {
                    if (admitted != null) ZoneObserverSession.unorderedPacket(admitted.player());
                    return;
                }
                // Placement uses LivingEntity.yHeadRot, while the preceding native move updates yRot.
                if (epoch > 0 && packet instanceof ServerboundUseItemOnPacket) ZoneInteractionLook.syncPlacementView(play.player);
            }
            packet.handle(listener);
            if (admitted != null && movement(packet)) ZoneObserverSession.movementDispatched(admitted.player(), admitted.epoch());
        } finally {
            if (admitted != null) synchronized (ADMITTED) { ADMITTED.remove(packet); }
        }
    }

    public static Runnable submitChatCommand(Runnable action, Packet<?> packet, ServerGamePacketListenerImpl listener) {
        return guardCommand(action, packet, listener);
    }

    public static Runnable guardCommand(Runnable action, Packet<?> packet, ServerGamePacketListenerImpl listener) {
        var player = listener.player;
        Admitted admission;
        synchronized (ADMITTED) { admission = ADMITTED.get(packet); }
        long epoch = admission != null && admission.player() == player ? admission.epoch() : 0;
        return () -> {
            if (listener.player == player && ZoneObserverSession.packetEpoch(player) == epoch) action.run();
        };
    }

    static boolean movement(Packet<?> packet) {
        if (packet instanceof ServerboundPlayerCommandPacket command) return switch (command.getAction()) {
            case PRESS_SHIFT_KEY, RELEASE_SHIFT_KEY, START_SPRINTING, STOP_SPRINTING -> true;
            default -> false;
        };
        return packet instanceof ServerboundMovePlayerPacket || packet instanceof ServerboundPlayerAbilitiesPacket;
    }

    private static boolean exempt(Packet<?> packet) {
        return packet instanceof ServerboundAcceptTeleportationPacket || ModernPlatform.exempt(packet);
    }

    private ZoneServerWake() {}
}
