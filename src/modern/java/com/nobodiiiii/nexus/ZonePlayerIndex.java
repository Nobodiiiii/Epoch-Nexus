package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import java.util.List;
import java.util.UUID;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;

/** The native index keeps its ticket owner. Only spatial values follow the logical player. */
public final class ZonePlayerIndex {
    ZonePlayerIndex() {}

    private ServerPlayer resident;
    private ActorBody body;
    private ZoneSessionState.CountWindow window;
    private boolean spectator, spectatorTickets;

    private void sync(ServerLevel level, ZoneSessionState.CountWindow next, ActorBody member) {
        var player = level.players().size()==1 ? level.players().get(0) : null;
        if (player==null || player.isRemoved() || ForgeWorldAdapter.level(player)!=level) {
            release(level);
            return;
        }
        boolean mode = member==null ? !ZoneObserverSession.spatialOwner(player) || player.isSpectator()
                : member.has(ActorBody.SPECTATOR);
        boolean tickets = level.getGameRules().getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS);
        boolean changed = resident!=player || next!=window || mode!=spectator || tickets!=spectatorTickets
                || (body==null ? member!=null : member==null || !body.key().equals(member.key()));
        resident = player;
        window = next;
        body = member;
        spectator = mode;
        spectatorTickets = tickets;
        if (changed) level.getChunkSource().move(player);
    }

    void release(ServerLevel level) {
        var prior = resident;
        boolean projected = body!=null;
        resident = null;
        body = null;
        window = null;
        if (projected && !WorldAccess.closing() && prior!=null && !prior.isRemoved()
                && level.players().size()==1 && level.players().get(0)==prior)
            level.getChunkSource().move(prior);
    }

    static ZoneSessionState.CountWindow window(ModernTerrain world, ServerLevel level) {
        if (!Features.ENTITY_QUERY || !world.referencesLive() || WorldAccess.closing() || level.players().size()!=1) return null;
        var session = ZoneLocalSession.state();
        var window = session == null ? null : session.counts();
        if (window == null || window.scope.layoutRevision()!=world.view.layout()
                || session.ownsAuthority(window.scope)==WorldAccess.zoneObserver()) return null;
        var player = level.players().get(0);
        if (player.isRemoved() || ForgeWorldAdapter.level(player)!=level) return null;
        if (session.ownsAuthority(window.scope))
            return ZoneObserverSession.ownsPlayer(player,window.scope.epoch()) ? window : null;
        return ZoneObserverSession.observes(player) ? window : null;
    }

    static void syncIndex(ServerLevel level) {
        if (!(ZoneWorld.of(level) instanceof ModernTerrain world)) return;
        var window = window(world,level);
        if (window==null) {
            ZoneSpawnCounts.withdraw(world);
            world.playerIndex.release(level);
            return;
        }
        ZoneSpawnCounts.sync(world,level);
        ActorBody member = null;
        if (WorldAccess.zoneObserver() && world.raw==0 && window.peer()!=null) {
            var players = world.actors.players();
            if (players.size()==1 && world.playerGeneration(players.get(0))==window)
                member = players.get(0);
        }
        world.playerIndex.sync(level,window,member);
    }

    private static ActorBody indexed(Entity nativeKey) {
        if (!(nativeKey instanceof ServerPlayer player) || !WorldAccess.zoneObserver()
                || !(ZoneWorld.of(ForgeWorldAdapter.level(player)) instanceof ModernTerrain world)) return null;
        var index = world.playerIndex;
        var body = index.body;
        if (body==null || index.resident!=player || player.isRemoved() || !world.referencesLive()
                || !ZoneObserverSession.observes(player)) return null;
        if (index.window==null || index.window.peer()==null
                || index.window.scope.layoutRevision()!=world.view.layout()) return null;
        // A synchronous owner receipt can update this same incarnation before
        // the next index pass. Never expose the previous sample in its place.
        var current = world.actors.lookup(body.key());
        return current!=null && world.playerGeneration(current)==index.window ? current : null;
    }

    public static boolean indexSpectator(ServerPlayer player) {
        var projected = indexed(player);
        if (projected!=null) return projected.has(ActorBody.SPECTATOR);
        return !ZoneObserverSession.spatialOwner(player) || player.isSpectator();
    }
    public static double indexX(Entity entity) {
        var projected = indexed(entity);
        return projected == null ? entity.getX() : projected.x();
    }
    public static double indexZ(Entity entity) {
        var projected = indexed(entity);
        return projected == null ? entity.getZ() : projected.z();
    }

    // Use a physical player only for a local, active roster entry. In particular,
    // a projection can qualify a chunk but cannot qualify its observer as a player.
    public static boolean objectCandidate(ServerPlayer player) {
        return ZoneObserverSession.spatialOwner(player);
    }

    public interface Membership { boolean nexus$hasMember(ChunkPos pos); }

    /** A spatial result has no connection, inventory, menu, entity or world reference. */
    public record Member(UUID uuid, double x, double y, double z, boolean creative) {}

    private static ActorBody projectedMember(ChunkMap map, ChunkPos pos) {
        if (!Features.ENTITY_QUERY || !WorldAccess.zoneObserver()) return null;
        var server = ModernPlatform.server();
        if (server==null || !server.isSameThread()) return null;
        var level = server.overworld();
        if (level.getChunkSource().chunkMap!=map || level.players().size()!=1) return null;
        var body = indexed(level.players().get(0));
        return body!=null && ((Membership)map).nexus$hasMember(pos) ? body : null;
    }

    /** Same native eligibility as ChunkMap, with an immutable result on both sides. */
    public static List<Member> members(ChunkMap map, ChunkPos pos) {
        var body = projectedMember(map,pos);
        if (body!=null) return List.of(new Member(body.key().uuid(),body.x(),body.y(),body.z(),body.has(ActorBody.CREATIVE)));
        return map.getPlayersCloseForSpawning(pos).stream().map(p ->
            new Member(p.getUUID(),p.getX(),p.getY(),p.getZ(),p.isCreative())).toList();
    }

    public static List<?> countKeys(ChunkMap map, ChunkPos pos) {
        var body = projectedMember(map,pos);
        return body==null ? map.getPlayersCloseForSpawning(pos) : List.of(body.key());
    }

    static ZoneWorld playerQuery(Object receiver) {
        if (!(receiver instanceof ServerLevel level) || level.players().size()!=1
                || indexed(level.players().get(0)) == null) return null;
        var world = ZoneWorld.of(level);
        return world.raw == 0 ? world : null;
    }
}
