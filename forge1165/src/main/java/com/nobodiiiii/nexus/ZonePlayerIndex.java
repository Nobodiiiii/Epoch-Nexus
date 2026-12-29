package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.world.GameRules;
import net.minecraft.world.server.ServerWorld;

/** Forge 36 keeps the resident as its ticket key. Only the native distance
 * and spectator inputs follow the player of the current authenticated scope. */
public abstract class ZonePlayerIndex extends ZoneWorld {
    final ServerWorld indexLevel;
    ZoneSpawnCounts census;
    private ServerPlayerEntity resident;
    private ActorBody body;
    private ZoneSessionState.CountWindow window;
    private boolean spectator, spectatorTickets;

    ZonePlayerIndex(ServerWorld level) {
        super(level);
        indexLevel=level;
    }

    @Override final Object playerGeneration(ActorBody actor) {
        if (actor.key().playerEpoch()<=0) return this;
        ZoneSessionState session=ZoneLocalSession.state();
        ZoneSessionState.CountWindow counts=session==null ? null : session.counts();
        if (counts==null) return null;
        ZoneSessionState.State state=counts.scope;
        return state.epoch()==actor.key().playerEpoch() && !session.ownsAuthority(state)
            && state.layoutRevision()==view.layout() && residentObserver(actor.key())!=null
            && !actors.local(actor.key().uuid()) && actors.lookup(actor.key())!=null ? counts : null;
    }

    private ServerPlayerEntity player() {
        if (indexLevel.players().size()!=1) return null;
        ServerPlayerEntity player=indexLevel.players().get(0);
        return player.removed || player.getLevel()!=indexLevel ? null : player;
    }

    final ZoneSessionState.CountWindow currentWindow() {
        if (!Features.ENTITY_QUERY || !referencesLive() || WorldAccess.closing()) return null;
        ZoneSessionState session=ZoneLocalSession.state();
        ZoneSessionState.CountWindow counts=session==null ? null : session.counts();
        if (counts==null || counts.scope.layoutRevision()!=view.layout()
                || session.ownsAuthority(counts.scope)==WorldAccess.zoneObserver()) return null;
        LegacyWorld server=LegacyHooks.integrated();
        ServerPlayerEntity player=player();
        if (server==null || player==null || server.resident()!=player) return null;
        if (session.ownsAuthority(counts.scope))
            return server.player.owns() && server.player.epoch()==counts.scope.epoch() ? counts : null;
        return !server.player.owns() && !LegacyHooks.playerActive(player) ? counts : null;
    }

    final void syncIndex() {
        ZoneSessionState.CountWindow next=currentWindow();
        if (next==null) {
            releasePlayerIndex();
            return;
        }
        ZoneSpawnCounts.sync(this,next);
        ActorBody member=null;
        if (WorldAccess.zoneObserver() && raw==0 && next.peer()!=null) {
            java.util.List<ActorBody> players=actors.players();
            if (players.size()==1 && playerGeneration(players.get(0))==next) member=players.get(0);
        }
        ServerPlayerEntity player=player();
        boolean mode=member==null ? !spatialOwner(player) || player.isSpectator() : member.has(ActorBody.SPECTATOR);
        boolean tickets=indexLevel.getGameRules().getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS);
        boolean changed=resident!=player || window!=next || mode!=spectator || spectatorTickets!=tickets
            || (body==null ? member!=null : member==null || !body.key().equals(member.key()));
        resident=player;
        window=next;
        body=member;
        spectator=mode;
        spectatorTickets=tickets;
        if (changed) indexLevel.getChunkSource().move(player);
    }

    @Override final void releasePlayerIndex() {
        ZoneSpawnCounts.withdraw(this);
        ServerPlayerEntity prior=resident;
        boolean projected=body!=null;
        resident=null;
        window=null;
        body=null;
        if (projected && !WorldAccess.closing() && prior!=null && prior==player())
            indexLevel.getChunkSource().move(prior);
    }

    private static boolean spatialOwner(ServerPlayerEntity player) {
        LegacyWorld server=LegacyHooks.integrated();
        return server==null || server.box==null || server.box.archived() || server.resident()!=player || server.player.owns();
    }

    private static ActorBody indexed(Entity key) {
        if (!(key instanceof ServerPlayerEntity) || !WorldAccess.zoneObserver() || key.removed) return null;
        ZonePlayerIndex index=(ZonePlayerIndex)of(key.level);
        if (index==null || index.resident!=key || index.body==null || !index.referencesLive()
                || index.window==null || index.window.peer()==null || index.window.scope.layoutRevision()!=index.view.layout())
            return null;
        ActorBody current=index.actors.lookup(index.body.key());
        return current!=null && index.playerGeneration(current)==index.window ? current : null;
    }

    public static boolean spectator(ServerPlayerEntity player) {
        ActorBody member=indexed(player);
        return member!=null ? member.has(ActorBody.SPECTATOR) : !spatialOwner(player) || player.isSpectator();
    }

    public static double x(Entity player) {
        ActorBody member=indexed(player);
        return member==null ? player.getX() : member.x();
    }

    public static double z(Entity player) {
        ActorBody member=indexed(player);
        return member==null ? player.getZ() : member.z();
    }

    static ZoneWorld playerQuery(Object level) {
        ZonePlayerIndex index=(ZonePlayerIndex)of(level);
        return index!=null && index.raw==0 && indexed(index.player())!=null ? index : null;
    }
}
