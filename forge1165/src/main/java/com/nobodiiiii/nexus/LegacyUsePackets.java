package com.nobodiiiii.nexus;

import io.netty.channel.*;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.client.CCustomPayloadPacket;
import net.minecraft.network.play.client.CPlayerTryUseItemPacket;
import net.minecraft.network.play.client.CPlayerTryUseItemOnBlockPacket;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable;

/** Provenance stays inside one integrated connection. The native payload and its handlers are untouched. */
final class LegacyUsePackets {
    private static final ThreadLocal<LegacyUsePackets> sending=new ThreadLocal<>();
    private static final ThreadLocal<LegacyUsePackets> receiving=new ThreadLocal<>();
    private final java.util.Set<Cancellable> pending=new java.util.LinkedHashSet<>();
    private final LegacyWorld world;
    private final LegacyHeldUse use;
    private final LegacyInteraction.Target open;
    private final NetworkManager server;
    private NetworkManager client;
    private volatile boolean sealed;
    private boolean running;

    LegacyUsePackets(LegacyWorld world,LegacyHeldUse use,LegacyInteraction.Target open) {
        this.world=world;
        this.use=use;
        this.open=open;
        server=open.player.connection.connection;
    }

    private static final class Frame extends io.netty.util.AbstractReferenceCounted {
        final LegacyUsePackets origin;
        Object packet;
        Frame(LegacyUsePackets origin,Object packet) { this.origin=origin; this.packet=packet; }
        @Override public Frame touch(Object hint) { return this; }
        @Override protected void deallocate() {
            if (packet instanceof CCustomPayloadPacket) ((CCustomPayloadPacket)packet).getInternalData().release();
        }
    }

    void bindServer() {
        ChannelPipeline pipe=server.channel().pipeline();
        if (pipe.get("nexus_use_in")!=null) return;
        // Before Forge replaces a registered custom payload with its inbound proxy.
        pipe.addFirst("nexus_use_in",new Receiver());
    }
    private static final class Receiver extends ChannelInboundHandlerAdapter {
        @Override public void channelRead(ChannelHandlerContext ctx,Object msg) {
            if (!(msg instanceof Frame)) { ctx.fireChannelRead(msg); return; }
            Frame frame=(Frame)msg;
            LegacyUsePackets origin=frame.origin, prior=receiving.get();
            try {
                if (origin.server.channel()!=ctx.channel() || origin.sealed || !origin.use.admitted()) return;
                Object packet=frame.packet;
                frame.packet=null; // The native handler now owns the payload reference.
                receiving.set(origin);
                ctx.fireChannelRead(packet);
            } finally {
                if (prior==null) receiving.remove(); else receiving.set(prior);
                frame.release();
            }
        }
    }

    void bindClient(NetworkManager connection) {
        client=connection;
        ChannelPipeline pipe=client.channel().pipeline();
        if (pipe.get("nexus_use_out")!=null) return;
        // Outbound order is reversed. Wrap the actual packet after Forge converts its proxy.
        pipe.addFirst("nexus_use_out",new Sender());
    }
    private static final class Sender extends ChannelOutboundHandlerAdapter {
        @Override public void write(ChannelHandlerContext ctx,Object msg,ChannelPromise promise) {
            LegacyUsePackets origin=sending.get();
            if (origin!=null && origin.client.channel()==ctx.channel() &&
                    (msg instanceof CCustomPayloadPacket || msg instanceof CPlayerTryUseItemOnBlockPacket
                        || msg instanceof CPlayerTryUseItemPacket)) msg=new Frame(origin,msg);
            ctx.write(msg,promise);
        }
    }

    void send(Runnable dispatch) {
        LegacyUsePackets prior=sending.get();
        sending.set(this);
        try { dispatch.run(); }
        finally { if (prior==null) sending.remove(); else sending.set(prior); }
    }

    static Runnable bindSend(Runnable write,Object connection) {
        LegacyUsePackets origin=sending.get();
        return origin!=null && origin.client==connection ? ()->origin.send(write) : write;
    }

    static Runnable bindTask(Runnable task,Object listener) {
        LegacyUsePackets origin=receiving.get();
        if (origin==null || origin.open.player.connection!=listener) return task;
        return () -> {
            if (!origin.authorized()) return;
            ZoneHeldUse previous=ZoneHeldUse.taskScope(origin.use);
            try { task.run(); }
            finally { ZoneHeldUse.taskScope(previous); }
        };
    }

    void submit(Cancellable task) {
        synchronized (pending) {
            if (sealed) { task.discard(); return; }
            pending.add(task);
        }
        Cancellable delivery=new Cancellable() {
            @Override public void run() {
                synchronized (pending) { if (!pending.remove(task)) return; }
                execute(task);
            }
            @Override public void discard() {
                synchronized (pending) { if (!pending.remove(task)) return; }
                task.discard();
            }
        };
        if (!world.input(delivery)) delivery.discard();
    }

    boolean authorized() {
        return Thread.currentThread()==world.thread && world.serving() && world.interactions.target()==open
            && open.input==use && open.menu==null && open.loanLoaded && open.id.equals(open.loan.id()) && use.sameSession()
            && open.here() && open.player==world.resident() && open.player.connection.connection==server
            && server.isConnected() && world.interactions.validUse(open);
    }

    private void execute(Cancellable task) {
        boolean prior=running;
        running=true;
        ZoneHeldUse outer=ZoneHeldUse.taskScope(use);
        try {
            if (authorized()) task.run();
            else task.discard();
        } finally {
            ZoneHeldUse.taskScope(outer);
            running=prior;
        }
    }

    boolean executing() { return use.taskOwner() && authorized(); }

    boolean settle() {
        if (running) return false;
        synchronized (pending) { sealed=true; }
        while (true) {
            Cancellable task;
            synchronized (pending) {
                if (pending.isEmpty()) return true;
                task=pending.iterator().next();
                pending.remove(task);
            }
            execute(task);
        }
    }
}
