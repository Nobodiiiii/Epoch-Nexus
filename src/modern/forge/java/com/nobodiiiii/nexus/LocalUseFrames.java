package com.nobodiiiii.nexus;

import io.netty.channel.*;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;

/** Forge's in-memory channel transports packet objects directly, without a codec. */
final class LocalUseFrames extends io.netty.util.AbstractReferenceCounted {
    private final ZoneCrossInteraction.MenuAdmission origin;
    private Packet<?> packet;
    private LocalUseFrames(Packet<?> packet,ZoneCrossInteraction.MenuAdmission origin) {
        this.packet=packet;
        this.origin=origin;
    }
    @Override public LocalUseFrames touch(Object hint) { return this; }
    @Override protected void deallocate() { if (packet!=null) ModernPlatform.discard(packet); }

    static void send(Connection connection) {
        var pipe=connection.channel().pipeline();
        if (!connection.isMemoryConnection() || pipe.get("nexus_use_out")!=null) return;
        pipe.addFirst("nexus_use_out",new ChannelOutboundHandlerAdapter() {
            @Override public void write(ChannelHandlerContext ctx,Object msg,ChannelPromise promise) {
                if (msg instanceof Packet<?> packet) {
                    var origin=ZoneServerWake.writing(ctx.channel(),packet);
                    if (origin!=null) msg=new LocalUseFrames(packet,origin);
                }
                ctx.write(msg,promise);
            }
        });
    }

    static void receive(Connection connection) {
        var pipe=connection.channel().pipeline();
        if (!connection.isMemoryConnection() || pipe.get("nexus_use_in")!=null) return;
        pipe.addFirst("nexus_use_in",new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx,Object msg) {
                if (!(msg instanceof LocalUseFrames frame)) { ctx.fireChannelRead(msg); return; }
                try {
                    var packet=frame.packet;
                    frame.packet=null;
                    ZoneServerWake.decoded(packet,frame.origin);
                    ctx.fireChannelRead(packet);
                } finally { frame.release(); }
            }
        });
    }
}
