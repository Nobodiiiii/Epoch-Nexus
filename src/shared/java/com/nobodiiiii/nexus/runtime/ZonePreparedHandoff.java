package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.protocol.CrossingMessage;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** The identities and receipts carried by a prepared player crossing. */
public final class ZonePreparedHandoff {
    public static final String COMMIT = "zoneCommitPreparedCrossing";
    public static final int SNAPSHOT_BYTES = CrossingMessage.MAX_PAYLOAD_BYTES;

    public record Side(String instance, UUID process, String scope, long scopeEpoch) {
        public Side {
            if (instance == null || !instance.matches("[A-Za-z0-9_.-]{1,128}") || scopeEpoch < 1)
                throw new IllegalArgumentException("Invalid prepared crossing endpoint");
            Objects.requireNonNull(process);
            ZoneProtocol.requireScope(scope);
        }

        JsonObject json() { return object("instance", instance, "process", process.toString(), "scope", scope, "scopeEpoch", scopeEpoch); }

        static Side read(JsonObject data) {
            return new Side(string(data, "instance"), id(data, "process"), string(data, "scope"), number(data, "scopeEpoch"));
        }
    }

    public record Ticket(UUID session, UUID crossing, UUID player, long playerEpoch, long borderRevision,
                         Side source, Side target, String warmHash) {
        public Ticket {
            Objects.requireNonNull(session);
            Objects.requireNonNull(crossing);
            Objects.requireNonNull(player);
            requireHash(warmHash);
            if (playerEpoch < 1 || borderRevision < 0 || source.instance.equals(target.instance)
                || source.process.equals(target.process) || ZoneProtocol.MAIN.equals(source.scope) == ZoneProtocol.MAIN.equals(target.scope))
                throw new IllegalArgumentException("Invalid prepared crossing binding");
        }

        public JsonObject json() {
            return object("session", session.toString(), "crossing", crossing.toString(), "player", player.toString(), "playerEpoch", playerEpoch,
                "borderRevision", borderRevision, "source", source.json(), "target", target.json(), "warmHash", warmHash);
        }

        public static Ticket read(JsonObject data) {
            return new Ticket(id(data, "session"), id(data, "crossing"), id(data, "player"),
                number(data, "playerEpoch"), number(data, "borderRevision"), Side.read(data.getAsJsonObject("source")),
                Side.read(data.getAsJsonObject("target")), string(data, "warmHash"));
        }
    }

    public record SourceSealed(Ticket ticket, long finalInputSeq, String snapshotHash, JsonObject snapshot) {
        public SourceSealed {
            if (finalInputSeq < 0 || !hash(snapshot).equals(snapshotHash))
                throw new IllegalArgumentException("Invalid source seal");
            snapshot = snapshot.deepCopy();
        }

        @Override public JsonObject snapshot() { return snapshot.deepCopy(); }

        public JsonObject json() {
            return object("ticket", ticket.json(), "finalInputSeq", finalInputSeq, "snapshotHash", snapshotHash, "snapshot", snapshot.deepCopy());
        }

        public static SourceSealed read(JsonObject data) {
            return new SourceSealed(Ticket.read(data.getAsJsonObject("ticket")), number(data, "finalInputSeq"),
                string(data, "snapshotHash"), data.getAsJsonObject("snapshot"));
        }
    }

    public record TargetPrepared(Ticket ticket, long finalInputSeq, String snapshotHash, long landingVersion) {
        public TargetPrepared {
            requireHash(snapshotHash);
            if (finalInputSeq < 0 || landingVersion < 0) throw new IllegalArgumentException("Invalid target preparation");
        }

        public boolean matches(SourceSealed seal) {
            return ticket.equals(seal.ticket) && finalInputSeq == seal.finalInputSeq && snapshotHash.equals(seal.snapshotHash);
        }

        public JsonObject json() {
            return object("ticket", ticket.json(), "finalInputSeq", finalInputSeq, "snapshotHash", snapshotHash,
                "landingVersion", landingVersion);
        }

        public static TargetPrepared read(JsonObject data) {
            return new TargetPrepared(Ticket.read(data.getAsJsonObject("ticket")), number(data, "finalInputSeq"),
                string(data, "snapshotHash"), number(data, "landingVersion"));
        }
    }

    public record Receipt(UUID crossing, long newEpoch, long finalInputSeq, String snapshotHash) {
        public Receipt {
            Objects.requireNonNull(crossing);
            requireHash(snapshotHash);
            if (newEpoch < 2 || finalInputSeq < 0) throw new IllegalArgumentException("Invalid durable crossing receipt");
        }

        public boolean matches(TargetPrepared prepared) {
            return matches(prepared.ticket) && finalInputSeq == prepared.finalInputSeq && snapshotHash.equals(prepared.snapshotHash);
        }

        public boolean matches(Ticket ticket) {
            return crossing.equals(ticket.crossing) && newEpoch == Math.addExact(ticket.playerEpoch, 1);
        }

        public JsonObject json() {
            return object("crossingId", crossing.toString(), "newEpoch", newEpoch, "finalInputSeq", finalInputSeq, "snapshotHash", snapshotHash);
        }

        public static Receipt read(JsonObject data) {
            return new Receipt(id(data, "crossingId"), number(data, "newEpoch"), number(data, "finalInputSeq"), string(data, "snapshotHash"));
        }
    }

    public static String hash(JsonObject snapshot) {
        byte[] content = encode(Objects.requireNonNull(snapshot));
        if (content.length > SNAPSHOT_BYTES) throw new IllegalArgumentException("Prepared crossing snapshot exceeds the byte budget");
        return HexFormat.of().formatHex(sha256(content));
    }

    private static void requireHash(String hash) {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid prepared crossing digest");
    }

    private static UUID id(JsonObject data, String key) { return UUID.fromString(WorldZones.requireUuid(string(data, key))); }

    private ZonePreparedHandoff() {}
}
