package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.InputFence;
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
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.codec.StreamCodec;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** An ordered marker after frozen client input, acknowledged only on the native server task queue. */
public final class HandoffFence {
    private static final InputFence FENCE = new InputFence();
    record Marker(long id) implements CustomPacketPayload {
        static final Type<Marker> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(ModIdentity.ID, "handoff"));
        @Override public Type<Marker> type() { return TYPE; }
        void encode(FriendlyByteBuf out) { out.writeLong(id); }
        static Marker decode(FriendlyByteBuf in) { return new Marker(in.readLong()); }
    }

    record Motion(ZoneNativeInput.Marker value) implements CustomPacketPayload {
        static final Type<Motion> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(ModIdentity.ID, "motion"));
        @Override public Type<Motion> type() { return TYPE; }
        void encode(FriendlyByteBuf out) { value.encode(out); }
        static Motion decode(FriendlyByteBuf in) { return new Motion(ZoneNativeInput.Marker.decode(in)); }
    }

    record Arrival(ZoneNativeInput.Arrival value) implements CustomPacketPayload {
        static final Type<Arrival> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(ModIdentity.ID, "arrival"));
        @Override public Type<Arrival> type() { return TYPE; }
        void encode(FriendlyByteBuf out) { value.encode(out); }
        static Arrival decode(FriendlyByteBuf in) { return new Arrival(ZoneNativeInput.Arrival.decode(in)); }
    }

    static boolean ordered(CustomPacketPayload payload) { return payload instanceof Marker || payload instanceof Motion; }

    static void register(RegisterPayloadHandlersEvent event) {
        var channel = event.registrar("2").optional();
        // The default play handlers run on the receiving game thread in packet order.
        channel.playToServer(Marker.TYPE, StreamCodec.ofMember(Marker::encode, Marker::decode), (marker, ctx) -> {
            if (ctx.connection().isMemoryConnection()) receive(marker, ctx.connection(), Runnable::run);
        });
        channel.playToServer(Motion.TYPE, StreamCodec.ofMember(Motion::encode, Motion::decode), (packet, ctx) -> {
            if (ctx.connection().isMemoryConnection() && ctx.player() instanceof ServerPlayer sender
                && ModernPlatform.connection(sender) == ctx.connection())
                StreamingWorld.observeZoneMotion(sender.serverLevel(), sender, packet.value(), true);
        });
        channel.playToClient(Arrival.TYPE, StreamCodec.ofMember(Arrival::encode, Arrival::decode), (packet, ctx) -> {
            if (ctx.connection().isMemoryConnection()) ZoneNativeInput.receiveArrival(Minecraft.getInstance(), packet.value());
        });
    }

    static void sendArrival(ServerPlayer player, long epoch, ZonePlayerMotion motion, boolean resume) {
        PacketDistributor.sendToPlayer(player, new Arrival(new ZoneNativeInput.Arrival(player.getId(), epoch, motion, resume)));
    }
    static boolean grounded(Entity player) { return ForgeWorldAdapter.grounded(player); }
    static void sendZoneMotion(ZoneNativeInput.Marker marker) {
        if (marker != null) PacketDistributor.sendToServer(new Motion(marker));
    }

    static long drain(MinecraftServer server, Connection connection) throws Exception {
        return drain(server, connection, 15000);
    }

    static long drain(MinecraftServer server, Connection connection, long timeoutMillis) throws Exception {
        return drain(connection,
                id -> Minecraft.getInstance().execute(() -> PacketDistributor.sendToServer(new Marker(id))),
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
}
