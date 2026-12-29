package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import java.io.IOException;
import java.util.function.Predicate;

/** Whole-column projection chunks can be discarded without saving. They may expose samples
 * through the same local handlers, but have no durable reservations or debit endpoint. */
public final class ColumnResources implements ModernPorts.Host, AutoCloseable {
    private final ServerLevel level;
    private final ResourceScope.Columns scope;
    private final boolean special;
    private final ZoneBoxLink channel;
    private final Predicate<BlockPos> local;
    private final ModernPorts ports = new ModernPorts(this);
    private final WorldResources resources = new WorldResources(this,this::live);
    public final NeighborUpdates neighbors = new NeighborUpdates();
    private boolean closed;

    public ColumnResources(ServerLevel level, ResourceScope.Columns scope, boolean special,
                           ZoneBoxLink channel, Predicate<BlockPos> local) {
        this.level = level;
        this.scope = scope;
        this.special = special;
        this.channel = channel;
        this.local = local;
        if (!channel.scope().equals(ZoneProtocol.scope(scope.zoneId()))) throw new IllegalArgumentException("Wrong column scope");
        resources.connect(message -> channel.send(BoxWire.encode(scope,message)));
    }
    @Override public ResourceScope.Columns manifest() { return scope; }
    @Override public String instance() { return special ? scope.targetInstanceId() : scope.mainInstanceId(); }
    @Override public boolean special() { return special; }
    @Override public ServerLevel level() { return level; }
    @Override public ModernPorts ports() { return ports; }
    @Override public WorldResources resources() { return resources; }
    private boolean live() { return !closed && channel.open(); }
    @Override public boolean owns(BlockPos pos) {
        return scope.bounds().ownsBlock(pos.getX(),pos.getY(),pos.getZ()) == special;
    }
    @Override public BoxWire.Stock inspect(BoxWire.Stock query) {
        var at = BlockPos.of(query.position());
        return local.test(at) ? ModernPorts.Host.super.inspect(query) : null;
    }
    public boolean bound(ZoneBoxLink link, long layout) {
        return live() && link == channel && layout == scope.layoutRevision();
    }
    public void tick() throws IOException {
        for (int i=0;i<4;i++) {
            var bytes = channel.poll();
            if (bytes == null) break;
            var message = BoxWire.decode(scope,bytes);
            if (message instanceof NeighborUpdates.Packet packet) neighbors.receive(packet);
            else if (message != null) resources.receive(message);
        }
        if (!neighbors.idle()) neighbors.tick(message -> channel.send(BoxWire.encode(scope,message)),
            calls -> com.nobodiiiii.nexus.ZoneWorld.neighborCallbacks(level,false,() -> {
                for (var call:calls) com.nobodiiiii.nexus.ModernTerrain.dispatchNeighbor(level,call);
            }));
        resources.tick();
        if (com.nobodiiiii.nexus.Features.PORTS) ports.tick();
    }
    @Override public void close() {
        closed = true;
        resources.close();
        ports.close();
    }
}
