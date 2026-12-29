package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneTelemetry;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** Coordinates one player between two already-mounted native endpoints. */
public final class ZonePlayerHandoff {
    @FunctionalInterface public interface Journal {
        JsonElement call(String operation, JsonObject arguments, UUID request) throws IOException;
        /** Some native stores require a physical writer lock in addition to the journal epoch. */
        default boolean exclusiveNativeLease() { return false; }
    }
    @FunctionalInterface public interface StageObserver {
        void record(ZoneTelemetry.Event event, UUID crossing, long playerEpoch, long inputSequence);
    }
    public interface NativePlayer {
        // Commands are identified by crossing. Replays may repeat a native operation after a lost reply.
        JsonObject fence(UUID crossing, long finalInput) throws Exception;
        void prepare(UUID crossing, JsonObject snapshot) throws Exception;
        void demote(UUID crossing) throws Exception;
        void promote(UUID crossing, long playerEpoch, JsonObject snapshot) throws Exception;
        void cancelPreparation(UUID crossing) throws Exception;
        void resumeFencedSource(UUID crossing, long playerEpoch) throws Exception;
    }

    public interface PreparedPlayer extends NativePlayer {
        ZonePreparedHandoff.SourceSealed seal(ZonePreparedHandoff.Ticket ticket, long finalInput) throws Exception;
        ZonePreparedHandoff.TargetPrepared validate(ZonePreparedHandoff.SourceSealed seal) throws Exception;
        CompletableFuture<Void> demotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt);
        void promotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) throws Exception;
    }

    public record Endpoint(String scope, long scopeEpoch, NativePlayer player) {
        public Endpoint {
            ZoneProtocol.requireScope(scope);
            if (scopeEpoch < 1) throw new IllegalArgumentException("Invalid scope epoch");
            Objects.requireNonNull(player);
        }
    }

    public record Grant(ZoneProtocol.PlayerAuthority authority, long targetEpoch, JsonObject snapshot) {}

    private record InterruptedCrossing(Endpoint source, Endpoint destination, UUID id, long sourcePlayerEpoch,
                                       ZonePreparedHandoff.SourceSealed seal) {}

    private final WorldService service;
    private final Journal journal;
    private final UUID player;
    private final String coordinator;
    private final long worldEpoch;
    private volatile Grant routing;
    private InterruptedCrossing interrupted;
    private long routedThrough = -1, awaitingInput = -1;
    private StageObserver observer = (event, crossing, epoch, input) -> {};

    public ZonePlayerHandoff(WorldService service, UUID player, String coordinator, long worldEpoch) {
        this(Objects.requireNonNull(service), service::callZone, player, coordinator, worldEpoch);
    }

    public ZonePlayerHandoff(Journal journal, UUID player, String coordinator, long worldEpoch) {
        this(null, journal, player, coordinator, worldEpoch);
    }

    private ZonePlayerHandoff(WorldService service, Journal journal, UUID player, String coordinator, long worldEpoch) {
        this.service = service;
        this.journal = Objects.requireNonNull(journal);
        this.player = Objects.requireNonNull(player);
        if (Objects.requireNonNull(coordinator).isEmpty() || worldEpoch < 1) throw new IllegalArgumentException("Invalid coordinator world grant");
        this.coordinator = coordinator;
        this.worldEpoch = worldEpoch;
    }

    public void observe(StageObserver observer) { this.observer = Objects.requireNonNull(observer); }

    public synchronized Grant start(Endpoint main, JsonObject snapshot, JsonObject safeMainPosition) throws IOException {
        if (!ZoneProtocol.MAIN.equals(main.scope())) throw new IllegalArgumentException("Initial native player must be in main");
        Grant current = persisted();
        if (current == null) current = decode(request("zonePlayerStart", playerRequest("state", snapshot, "safePosition", safeMainPosition), UUID.randomUUID()));
        if (current.authority().phase != ZoneProtocol.Phase.READY || !current.authority().scope.equals(main.scope()))
            throw new IOException("玩家仍有跨界事务，需先恢复其当前权威实例");
        allow(current);
        return current;
    }

    public synchronized Grant cross(Endpoint source, Endpoint destination, long finalInput, JsonObject safeMainPosition) throws Exception {
        return cross(source, destination, UUID.randomUUID(), finalInput, safeMainPosition);
    }

    public synchronized Grant cross(Endpoint source, Endpoint destination, UUID id, long finalInput, JsonObject safeMainPosition) throws Exception {
        return cross(source, destination, id, finalInput, safeMainPosition, -1);
    }

    public synchronized Grant crossInitial(Endpoint source, Endpoint destination, long revision, JsonObject safeMainPosition) throws Exception {
        if (!ZoneProtocol.MAIN.equals(source.scope()) || ZoneProtocol.MAIN.equals(destination.scope()) || revision < 1)
            throw new IllegalArgumentException("Invalid initial zone activation");
        if (routing == null) throw new IOException("主区玩家尚未封存初始写权");
        return cross(source, destination, UUID.randomUUID(), routing.authority().lastInputSeq, safeMainPosition, revision);
    }

    public synchronized Grant crossPrepared(Endpoint source, Endpoint destination, ZonePreparedHandoff.Ticket ticket,
                                            long finalInput, JsonObject safeMainPosition, Consumer<JsonObject> onCommit) throws Exception {
        if (!(source.player() instanceof PreparedPlayer nativeSource) || !(destination.player() instanceof PreparedPlayer nativeTarget)
            || !matches(source, ticket.source()) || !matches(destination, ticket.target()) || !ticket.player().equals(player))
            throw new IOException("快路径端点与准备票据不匹配");
        Grant initial = routing;
        if (interrupted != null || initial == null || initial.authority().phase != ZoneProtocol.Phase.READY
            || !initial.authority().scope.equals(source.scope()) || initial.authority().playerEpoch != ticket.playerEpoch()
            || finalInput < Math.max(initial.authority().lastInputSeq, routedThrough))
            throw new IOException("准备票据的源玩家或输入截点已变化");
        UUID id = ticket.crossing();
        routing = null;
        ZonePreparedHandoff.SourceSealed seal;
        ZonePreparedHandoff.TargetPrepared prepared;
        try {
            seal = nativeSource.seal(ticket, finalInput);
            if (!ticket.equals(seal.ticket()) || finalInput != seal.finalInputSeq()) throw new IOException("源端封存与越界票据不匹配");
            observer.record(ZoneTelemetry.Event.SOURCE_SEALED, id, ticket.playerEpoch(), finalInput);
            prepared = nativeTarget.validate(seal);
            if (!prepared.matches(seal)) throw new IOException("目标未准备相同的封存快照");
            observer.record(ZoneTelemetry.Event.TARGET_PREPARED, id, ticket.playerEpoch(), finalInput);
        } catch (Exception unavailable) {
            // The log has not seen a fast CAS. The normal fence can drain and reuse a native seal for this crossing.
            routing = initial;
            try { return cross(source, destination, id, finalInput, safeMainPosition); }
            catch (Exception failure) {
                failure.addSuppressed(unavailable);
                throw failure;
            }
        }

        var crossing = new InterruptedCrossing(source, destination, id, ticket.playerEpoch(), seal);
        interrupted = crossing;
        try {
            JsonObject args = playerRequest("preparedHandoff", ZoneProtocol.PREPARED_HANDOFF, "seal", seal.json(),
                "prepared", prepared.json());
            if (safeMainPosition != null && ZoneProtocol.MAIN.equals(source.scope())) args.add("safePosition", safeMainPosition);
            JsonObject committed = request(ZonePreparedHandoff.COMMIT, args, id);
            var receipt = ZonePreparedHandoff.Receipt.read(committed);
            if (!receipt.matches(prepared)) throw new IOException("交接回执与目标准备不匹配");
            onCommit.accept(committed);
            var demotion = nativeSource.demotePrepared(ticket, receipt);
            if (journal.exclusiveNativeLease()) demotion.get(2, TimeUnit.SECONDS);
            nativeTarget.promotePrepared(ticket, receipt);
            observer.record(ZoneTelemetry.Event.TARGET_APPLIED, id, receipt.newEpoch(), finalInput);
            if (!journal.exclusiveNativeLease()) demotion.get(2, TimeUnit.SECONDS);
            var authority = initial.authority().commitPrepared(id, destination.scope(), finalInput);
            var grant = new Grant(authority, destination.scopeEpoch(), seal.snapshot());
            allow(grant);
            interrupted = null;
            return grant;
        } catch (Exception failure) {
            try { rollbackIfUncommitted(crossing, persisted()); }
            catch (Exception rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    private static boolean matches(Endpoint endpoint, ZonePreparedHandoff.Side side) {
        return endpoint.scope().equals(side.scope()) && endpoint.scopeEpoch() == side.scopeEpoch();
    }

    private Grant cross(Endpoint source, Endpoint destination, UUID id, long finalInput, JsonObject safeMainPosition,
                        long activationRevision) throws Exception {
        Objects.requireNonNull(id);
        Grant initial = persisted();
        if (interrupted != null || Objects.requireNonNull(source).scope().equals(destination.scope()) || initial == null
            || initial.authority().phase != ZoneProtocol.Phase.READY || !initial.authority().scope.equals(source.scope())
            || finalInput < Math.max(initial.authority().lastInputSeq, routedThrough))
            throw new IOException("跨界端点不匹配，或输入尚未通过源端围栏");
        var crossing = new InterruptedCrossing(source, destination, id, initial.authority().playerEpoch, null);
        interrupted = crossing;
        routing = null;
        try {
            long epoch = initial.authority().playerEpoch;
            JsonObject snapshot = source.player().fence(id, finalInput);
            JsonObject args = playerRequest("sourceScopeEpoch", source.scopeEpoch(), "targetScopeEpoch", destination.scopeEpoch(),
                "targetScope", destination.scope(), "state", snapshot, "inputSeq", finalInput);
            JsonObject commit = playerRequest();
            if (activationRevision > 0) {
                for (JsonObject request : new JsonObject[]{args, commit}) {
                    request.addProperty("initialActivation", true);
                    request.addProperty("expectedRevision", activationRevision);
                }
            }
            if (safeMainPosition != null && ZoneProtocol.MAIN.equals(source.scope())) args.add("safePosition", safeMainPosition);
            step(id, "fence", epoch, args);
            observer.record(ZoneTelemetry.Event.FENCED, id, epoch, finalInput);
            destination.player().prepare(id, snapshot.deepCopy());
            step(id, "prepare", epoch, playerRequest());
            observer.record(ZoneTelemetry.Event.PREPARED, id, epoch, finalInput);
            source.player().demote(id);
            Grant committed = step(id, "commit", epoch, commit);
            observer.record(ZoneTelemetry.Event.COMMITTED, id, committed.authority().playerEpoch, finalInput);
            destination.player().promote(id, committed.authority().playerEpoch, committed.snapshot().deepCopy());
            allow(committed);
            interrupted = null;
            return committed;
        } catch (Exception failure) {
            try { rollbackIfUncommitted(crossing, persisted()); }
            catch (Exception rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }

    /** Retry a lost native reply while both resident endpoints still use the same scope leases. */
    public synchronized void retryInterrupted() throws Exception {
        var crossing = interrupted;
        if (crossing == null) return;
        var current = persisted();
        if (rollbackIfUncommitted(crossing, current)) return;
        if (current == null || !crossing.id().equals(current.authority().crossingId)
                || current.authority().playerEpoch != Math.addExact(crossing.sourcePlayerEpoch(), 1))
            throw new IOException("待恢复的跨界事务与当前写权不一致");
        if (crossing.seal() != null && crossing.source().player() instanceof PreparedPlayer nativeSource) {
            var seal = crossing.seal();
            var demotion = nativeSource.demotePrepared(seal.ticket(), new ZonePreparedHandoff.Receipt(crossing.id(),
                current.authority().playerEpoch, seal.finalInputSeq(), seal.snapshotHash()));
            if (journal.exclusiveNativeLease()) demotion.get(2, TimeUnit.SECONDS);
        }
        recover(crossing.destination(), current);
    }

    private boolean rollbackIfUncommitted(InterruptedCrossing crossing, Grant latest) throws Exception {
        long epoch = crossing.sourcePlayerEpoch();
        UUID id = crossing.id();
        if (latest == null || latest.authority().playerEpoch != epoch
                || !latest.authority().scope.equals(crossing.source().scope())) return false;
        var authority = latest.authority();
        if (authority.phase == ZoneProtocol.Phase.FENCED || authority.phase == ZoneProtocol.Phase.PREPARED) {
            if (!id.equals(authority.crossingId)) return false;
            latest = step(id, "abort", epoch, playerRequest());
        } else if (authority.phase != ZoneProtocol.Phase.READY) return false;
        crossing.source().player().resumeFencedSource(id, epoch);
        allow(latest);
        interrupted = null;
        // An unreachable observer cannot activate a canceled preparation without a committed grant.
        crossing.destination().player().cancelPreparation(id);
        return true;
    }

    public synchronized Grant recover(Endpoint destination) throws Exception {
        return recover(destination, persisted());
    }

    private Grant recover(Endpoint destination, Grant current) throws Exception {
        if (current == null || !current.authority().scope.equals(destination.scope()) || current.targetEpoch() != destination.scopeEpoch()
            || current.authority().phase != ZoneProtocol.Phase.COMMITTED && current.authority().phase != ZoneProtocol.Phase.RECOVERING)
            throw new IOException("没有可由目标实例接管的已提交玩家状态");
        routing = null;
        UUID crossing = current.authority().crossingId;
        long epoch = current.authority().playerEpoch;
        Grant recovering = current.authority().phase == ZoneProtocol.Phase.RECOVERING ? current : step(crossing, "recover", epoch, playerRequest());
        destination.player().prepare(crossing, recovering.snapshot().deepCopy());
        destination.player().promote(crossing, epoch, recovering.snapshot().deepCopy());
        allow(recovering);
        if (interrupted != null && crossing.equals(interrupted.id())) interrupted = null;
        observer.record(ZoneTelemetry.Event.RECOVERED, crossing, epoch, recovering.authority().lastInputSeq);
        return recovering;
    }

    /** Called at the physical-input delivery point. Repeated and fenced sequences are rejected. */
    public synchronized boolean route(String scope, long playerEpoch, long inputSequence) {
        if (routing == null || awaitingInput != -1 || inputSequence <= routedThrough
            || !routing.authority().accepts(scope, playerEpoch, inputSequence)) return false;
        routedThrough = inputSequence;
        if (routing.authority().crossingId != null) awaitingInput = inputSequence;
        return true;
    }

    public synchronized Grant acknowledge(String scope, long epoch, long inputSequence) throws IOException {
        if (routing == null || inputSequence != awaitingInput || !routing.authority().accepts(scope, epoch, inputSequence)
            || routing.authority().crossingId == null) throw new IOException("当前输入回执不属于已接管的跨界事务");
        Grant ready = step(routing.authority().crossingId, "resume", epoch,
            playerRequest("inputSeq", inputSequence, "targetScopeEpoch", routing.targetEpoch()));
        routing = ready;
        awaitingInput = -1;
        return ready;
    }

    public synchronized Grant acknowledgeNativeInput(String scope, long epoch, long inputSequence) throws IOException {
        if (awaitingInput != inputSequence && !route(scope, epoch, inputSequence))
            throw new IOException("真实输入回执未通过当前玩家代次围栏");
        return acknowledge(scope, epoch, inputSequence);
    }

    /** Resolve an arrival with no input receipt. An unfocused destination has not admitted gameplay. */
    public synchronized Grant resolvePresentation(UUID crossing, long epoch, boolean focused, String sourceScope,
                                                   JsonObject sourcePosition) throws IOException {
        var current = persisted();
        // The journal may have committed just before its reply was lost. Only the
        // still outstanding crossing can adopt that exact READY transition.
        if (routing != null && routing.authority().playerEpoch == epoch && crossing.equals(routing.authority().crossingId)
            && current != null && current.authority().phase == ZoneProtocol.Phase.READY
            && current.authority().lastInputSeq == routing.authority().lastInputSeq
            && current.authority().playerEpoch == (focused ? epoch : Math.addExact(epoch, 1))
            && current.authority().scope.equals(focused ? routing.authority().scope : sourceScope)) {
            allow(current);
            interrupted = null;
            return current;
        }
        if (current == null || current.authority().playerEpoch != epoch || !crossing.equals(current.authority().crossingId)
            || current.authority().phase != ZoneProtocol.Phase.COMMITTED && current.authority().phase != ZoneProtocol.Phase.RECOVERING)
            return null;
        Grant ready = focused ? step(crossing, "finishArrival", epoch, playerRequest())
            : step(crossing, "returnUnfocused", epoch, playerRequest("sourceScope", sourceScope, "safePosition", sourcePosition));
        allow(ready);
        interrupted = null;
        return ready;
    }

    public synchronized Grant finishUnlockReturn(UUID crossing, String source) throws IOException {
        Grant ready = step(crossing, "finishUnlockReturn", routing.authority().playerEpoch, playerRequest("sourceScope", source));
        allow(ready);
        return ready;
    }

    public synchronized ZoneViewChannel bindViews(String session, String specialScope) throws IOException {
        if (service == null) throw new IOException("该玩家日志由原生方块盒管理");
        if (routing == null) throw new IOException("当前玩家没有可用的画面写权");
        String scope = ZoneProtocol.requireScope(specialScope);
        if (ZoneProtocol.MAIN.equals(scope)) throw new IllegalArgumentException("The second viewpoint must be a zone scope");
        JsonObject args = playerRequest("session", session, "zoneId", scope.substring(5), "playerEpoch", routing.authority().playerEpoch);
        request("zoneBindView", args, UUID.randomUUID());
        return new ZoneViewChannel(service, session, coordinator);
    }

    public ZoneProtocol.PlayerAuthority authority() {
        Grant current = routing;
        return current == null ? null : current.authority();
    }

    private void allow(Grant grant) {
        routing = grant;
        routedThrough = grant.authority().lastInputSeq;
        awaitingInput = -1;
    }

    private Grant persisted() throws IOException {
        JsonElement current = journal.call("zonePlayerStatus", object("playerUuid", player.toString()), UUID.randomUUID());
        return current.isJsonNull() ? null : decode(current.getAsJsonObject());
    }

    private JsonObject playerRequest(Object... fields) {
        JsonObject args = object(fields);
        args.addProperty("owner", coordinator);
        args.addProperty("epoch", worldEpoch);
        args.addProperty("playerUuid", player.toString());
        return args;
    }

    private Grant step(UUID crossing, String operation, long epoch, JsonObject args) throws IOException {
        UUID receipt = UUID.nameUUIDFromBytes((crossing + ":" + operation).getBytes(StandardCharsets.UTF_8));
        args.addProperty("crossingId", crossing.toString());
        args.addProperty("step", operation);
        args.addProperty("playerEpoch", epoch);
        return decode(request("zonePlayerStep", args, receipt));
    }

    private JsonObject request(String operation, JsonObject args, UUID receipt) throws IOException {
        return journal.call(operation, args, receipt).getAsJsonObject();
    }

    private static Grant decode(JsonObject result) {
        String crossing = string(result, "crossingId", ""), target = string(result, "targetScope", "");
        var phase = ZoneProtocol.Phase.valueOf(string(result, "phase"));
        var authority = new ZoneProtocol.PlayerAuthority(string(result, "ownerScope"), number(result, "playerEpoch"), number(result, "lastInputSeq"),
            crossing.isEmpty() ? null : UUID.fromString(crossing), target.isEmpty() ? null : target, phase);
        return new Grant(authority, number(result, "targetScopeEpoch", -1), result.getAsJsonObject("state"));
    }
}
