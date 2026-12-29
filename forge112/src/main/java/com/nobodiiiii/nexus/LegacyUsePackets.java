package com.nobodiiiii.nexus;

import io.netty.channel.*;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.client.CPacketCustomPayload;
import net.minecraft.network.play.client.CPacketPlayerTryUseItem;
import net.minecraft.network.play.client.CPacketPlayerTryUseItemOnBlock;
import net.minecraft.util.Util;
import org.apache.logging.log4j.Logger;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;

/** Provenance stays inside one integrated connection. The native payload and its handlers are untouched. */
final class LegacyUsePackets {
    private static final ThreadLocal<LegacyUsePackets> sending=new ThreadLocal<>();
    private static final ThreadLocal<LegacyUsePackets> receiving=new ThreadLocal<>();
    private static final ThreadLocal<LegacyUsePackets> ordering=new ThreadLocal<>();
    private static final ConcurrentHashMap<FutureTask<?>,Ticket> pending=new ConcurrentHashMap<>();
    private static final class Ticket {
        final LegacyUsePackets owner;
        final boolean issued;
        Ticket(LegacyUsePackets owner,boolean issued) { this.owner=owner; this.issued=issued; }
    }
    private final LegacyWorld world;
    private final LegacyHeldUse use;
    private final LegacyInteraction.Target open;
    private final NetworkManager server;
    private NetworkManager client;
    private volatile Queue<Object> queue;
    private volatile boolean sealed;
    private Ticket running;

    LegacyUsePackets(LegacyWorld world,LegacyHeldUse use,LegacyInteraction.Target open) {
        this.world=world;
        this.use=use;
        this.open=open;
        server=open.player.connection.netManager;
    }

    private static final class Frame extends io.netty.util.AbstractReferenceCounted {
        final LegacyUsePackets origin;
        Object packet;
        Frame(LegacyUsePackets origin,Object packet) { this.origin=origin; this.packet=packet; }
        @Override public Frame touch(Object hint) { return this; }
        @Override protected void deallocate() {
            if (packet instanceof CPacketCustomPayload) ((CPacketCustomPayload)packet).getBufferData().release();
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
                    (msg instanceof CPacketCustomPayload || msg instanceof CPacketPlayerTryUseItemOnBlock
                        || msg instanceof CPacketPlayerTryUseItem)) msg=new Frame(origin,msg);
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

    // Even a later release must not overtake a queued use. Ordering alone grants no pickup rights.
    void submit(com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable task) {
        boolean submitted=false;
        ordering.set(this);
        try {
            com.google.common.util.concurrent.ListenableFuture<?> queued=world.server.addScheduledTask(task);
            queued.addListener(()->{ if (queued.isCancelled()) task.discard(); },Runnable::run);
            submitted=true;
        } finally {
            ordering.remove();
            if (!submitted) task.discard();
        }
    }

    static Object inline(java.util.concurrent.Callable<?> task,Object server) throws Exception {
        LegacyUsePackets origin=receiving.get();
        if (origin==null) origin=ordering.get();
        if (origin!=null && origin.world.server==server && !origin.authorized())
            throw new IllegalStateException("Native task outlived its integrated connection");
        return task.call();
    }

    // Called under vanilla's queue monitor. Do not wait for the server or run callbacks here.
    static boolean enqueue(Queue<Object> tasks,Object value,Object server) {
        LegacyUsePackets origin=receiving.get();
        boolean issued=origin!=null;
        if (origin==null) origin=ordering.get();
        if (origin==null || origin.world.server!=server) return tasks.add(value);
        FutureTask<?> task=(FutureTask<?>)value;
        origin.queue=tasks;
        if (origin.sealed) {
            task.cancel(false);
            return false;
        }
        boolean added=tasks.add(task);
        if (added) pending.put(task,new Ticket(origin,issued));
        return added;
    }

    boolean authorized() {
        return Thread.currentThread()==world.thread && world.serving() && world.interactions.target()==open
            && open.input==use && open.menu==null && open.loanLoaded && open.id.equals(open.loan.id()) && use.sameSession()
            && open.here() && open.player==world.resident() && open.player.connection.netManager==server
            && server.isChannelOpen() && world.interactions.validUse(open);
    }

    static Object run(FutureTask<?> task,Logger logger) {
        Ticket ticket=pending.remove(task);
        if (ticket==null) {
            ZoneHeldUse prior=ZoneHeldUse.taskScope(null);
            try { return Util.runTask(task,logger); }
            finally { ZoneHeldUse.taskScope(prior); }
        }
        LegacyUsePackets origin=ticket.owner;
        if (task.isCancelled()) return null;
        if (!origin.authorized()) {
            task.cancel(false);
            ZoneHeldUse.diagnostic("useInputError","Expired native task "+origin.open.id);
            return null;
        }
        Ticket outer=origin.running;
        ZoneHeldUse prior=ZoneHeldUse.taskScope(ticket.issued ? origin.use : null);
        origin.running=ticket;
        try { return Util.runTask(task,logger); }
        finally { origin.running=outer; ZoneHeldUse.taskScope(prior); }
    }

    boolean executing() { return use.taskOwner() && authorized(); }

    // Normal completion is queued after the packets. A save or migration can close earlier,
    // including while the outer tick is suspended. Claim only this loan's already submitted
    // tasks in FIFO order, never wait for a later tick or pump unrelated server work.
    boolean settle() {
        if (running!=null) return false;
        sealed=true;
        Queue<Object> tasks=queue;
        if (tasks==null) return true;
        java.util.List<FutureTask<?>> remaining=new java.util.ArrayList<>();
        synchronized (tasks) {
            for (java.util.Iterator<Object> it=tasks.iterator();it.hasNext();) {
                Object value=it.next();
                Ticket ticket=pending.get(value);
                if (ticket!=null && ticket.owner==this) {
                    it.remove();
                    remaining.add((FutureTask<?>)value);
                }
            }
        }
        for (FutureTask<?> task:remaining) LegacyNative.runTask(task,org.apache.logging.log4j.LogManager.getLogger());
        return true;
    }
}
