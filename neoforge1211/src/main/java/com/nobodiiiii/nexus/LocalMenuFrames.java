package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.ZoneCrossInteraction.MenuAdmission;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.DefaultByteBufHolder;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;

/** 1.21.1 runs the packet codecs even on LocalChannel. Carry the menu
 * binding with the single encoded frame, without changing its bytes. */
final class LocalMenuFrames extends ChannelOutboundHandlerAdapter {
    private static final String NAME = "nexus_menu_frame";
    private MenuAdmission writing;

    private static final class Frame extends DefaultByteBufHolder {
        final MenuAdmission ticket;
        Frame(ByteBuf bytes, MenuAdmission ticket) {
            super(bytes);
            this.ticket = ticket;
        }
    }

    static void send(Connection connection) {
        var pipeline = connection.channel().pipeline();
        if (pipeline.get(NAME) != null) return;
        if (!connection.isMemoryConnection() || pipeline.get("encoder") == null)
            throw new IllegalStateException("Missing local menu packet encoder");
        var sender = new LocalMenuFrames();
        // Netty walks outbound handlers in reverse order. The native encoder
        // writes its buffer synchronously on this same channel's event loop.
        pipeline.addBefore("encoder", NAME + "_bytes", new ChannelOutboundHandlerAdapter() {
            @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                if (sender.writing != null && msg instanceof ByteBuf bytes)
                    msg = new Frame(bytes, sender.writing);
                ctx.write(msg, promise);
            }
        });
        pipeline.addAfter("encoder", NAME, sender);
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        var previous = writing;
        writing = msg instanceof Packet<?> packet ? ZoneServerWake.writing(ctx.channel(),packet) : null;
        if (writing==null && msg instanceof Packet<?> packet) writing=ZoneServerWake.takeOrigin(packet);
        try { ctx.write(msg, promise); }
        finally { writing = previous; }
    }

    static void receive(Connection connection) {
        var pipeline = connection.channel().pipeline();
        if (pipeline.get(NAME) != null) return;
        if (!connection.isMemoryConnection() || pipeline.get("decoder") == null)
            throw new IllegalStateException("Missing local menu packet decoder");
        var receiver = new Receiver();
        // Unwrap after inbound flow control. The holder delegates its reference
        // count to the buffer, whose one inbound reference passes to the decoder.
        pipeline.addBefore("decoder", NAME, new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (!(msg instanceof Frame frame)) {
                    ctx.fireChannelRead(msg);
                    return;
                }
                var previous = receiver.reading;
                receiver.reading = frame.ticket;
                try { ctx.fireChannelRead(frame.content()); }
                finally { receiver.reading = previous; }
            }
        });
        pipeline.addAfter("decoder", NAME + "_packet", receiver);
    }

    private static final class Receiver extends ChannelInboundHandlerAdapter {
        private MenuAdmission reading;

        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (reading != null && msg instanceof Packet<?> packet) {
                ZoneServerWake.decoded(packet, reading);
                reading = null;
            }
            ctx.fireChannelRead(msg);
        }
    }
}
