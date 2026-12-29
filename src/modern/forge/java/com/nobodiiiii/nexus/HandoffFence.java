package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.InputFence;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.*;
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraftforge.network.*;
import net.minecraftforge.network.simple.SimpleChannel;

/** An ordered marker after frozen client input, acknowledged only on the native server task queue. */
public final class HandoffFence {
    private static final InputFence FENCE = new InputFence();
    private static SimpleChannel network;

    static void register() {
        network = NetworkRegistry.newSimpleChannel(new ResourceLocation(ModIdentity.ID, "handoff"),
                () -> "2", HandoffFence::compatible, HandoffFence::compatible);
        network.registerMessage(0, Marker.class, Marker::encode, Marker::decode, HandoffFence::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        network.registerMessage(3, ZoneNativeInput.Arrival.class, ZoneNativeInput.Arrival::encode, ZoneNativeInput.Arrival::decode, HandoffFence::receiveArrival,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        network.registerMessage(2, ZoneNativeInput.Marker.class, ZoneNativeInput.Marker::encode,
                ZoneNativeInput.Marker::decode, HandoffFence::receiveZoneMotion, Optional.of(NetworkDirection.PLAY_TO_SERVER));
    }

    private static boolean compatible(String remote) {
        return "2".equals(remote) || NetworkRegistry.ABSENT.equals(remote) || NetworkRegistry.ACCEPTVANILLA.equals(remote);
    }

    static void sendArrival(ServerPlayer player, long epoch, ZonePlayerMotion motion, boolean resume) {
        network.sendTo(new ZoneNativeInput.Arrival(player.getId(), epoch, motion, resume), player.connection.connection,
            NetworkDirection.PLAY_TO_CLIENT);
    }

    private static void receiveArrival(ZoneNativeInput.Arrival arrival, Supplier<NetworkEvent.Context> supplied) {
        NetworkEvent.Context context = supplied.get();
        if (context.getDirection() == NetworkDirection.PLAY_TO_CLIENT)
            context.enqueueWork(() -> ZoneNativeInput.receiveArrival(Minecraft.getInstance(), arrival));
        context.setPacketHandled(true);
    }

    static boolean grounded(Entity player) { return ForgeWorldAdapter.grounded(player); }

    static void sendZoneMotion(ZoneNativeInput.Marker marker) {
        if (marker != null) network.sendToServer(marker);
    }

    private static void receiveZoneMotion(ZoneNativeInput.Marker marker, Supplier<NetworkEvent.Context> supplied) {
        NetworkEvent.Context context = supplied.get();
        var sender = context.getSender();
        if (context.getDirection() == NetworkDirection.PLAY_TO_SERVER && sender != null
            && sender.connection.connection == context.getNetworkManager())
            context.enqueueWork(() -> StreamingWorld.observeZoneMotion(ForgeWorldAdapter.level(sender), sender, marker, true));
        context.setPacketHandled(true);
    }

    static long drain(MinecraftServer server, Connection connection) throws Exception {
        return drain(server, connection, 15000);
    }

    static long drain(MinecraftServer server, Connection connection, long timeoutMillis) throws Exception {
        return drain(connection,
                id -> Minecraft.getInstance().execute(() -> network.sendToServer(new Marker(id))),
                connection::isConnected, server::managedBlock, timeoutMillis);
    }

    static long drain(Object connection, LongConsumer send, BooleanSupplier connected,
                      Consumer<BooleanSupplier> pump, long timeoutMillis) throws Exception {
        long started = System.nanoTime();
        try (InputFence.Request request = FENCE.begin(connection)) {
            send.accept(request.id);
            // managedBlock bypasses the normal tick budget while still running queued native input in order.
            request.await(pump, connected, timeoutMillis);
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    static void receive(Marker marker, Object connection, Consumer<Runnable> serverQueue) {
        FENCE.enqueue(connection, marker.id, serverQueue);
    }

    static void handle(Marker marker, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        if (context.getDirection() == NetworkDirection.PLAY_TO_SERVER)
            receive(marker, context.getNetworkManager(), task -> context.enqueueWork(task));
        context.setPacketHandled(true);
    }

    static final class Marker {
        final long id;
        Marker(long id) { this.id = id; }
        void encode(FriendlyByteBuf data) { data.writeLong(id); }
        static Marker decode(FriendlyByteBuf data) { return new Marker(data.readLong()); }
    }
}
