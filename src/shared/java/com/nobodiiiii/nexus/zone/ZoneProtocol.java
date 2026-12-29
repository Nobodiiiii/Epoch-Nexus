package com.nobodiiiii.nexus.zone;

import java.util.Objects;
import java.util.UUID;

public final class ZoneProtocol {
    public static final int SCHEMA = 4, VERSION = 9, PREPARED_HANDOFF = 2;
    public static final int FRAME_PIPELINE = 20, SESSION_PIPELINE = 20;
    public static final String MAIN = "main";
    public static final String PROJECTION_MARKER = "zone-projection.json";

    public enum Lifecycle { CREATING, ACTIVE, UNLOCKING, DEGRADED, ARCHIVED }
    public enum Phase { READY, FENCED, PREPARED, COMMITTED, RECOVERING }

    public static String scope(UUID zone) { return "zone:" + Objects.requireNonNull(zone); }

    public static String requireScope(String scope) {
        if (MAIN.equals(scope)) return scope;
        if (scope != null && scope.startsWith("zone:") && scope(UUID.fromString(scope.substring(5))).equals(scope)) return scope;
        throw new IllegalArgumentException("Invalid zone scope");
    }

    /** 单写权快照。存储层以当前快照和事务标识作为 CAS 前置条件。 */
    public static final class PlayerAuthority {
        public final String scope, target;
        public final long playerEpoch, lastInputSeq;
        public final UUID crossingId;
        public final Phase phase;

        public static PlayerAuthority ready(String scope, long epoch, long inputSeq) {
            return new PlayerAuthority(scope, epoch, inputSeq, null, null, Phase.READY);
        }

        public PlayerAuthority(String scope, long epoch, long inputSeq, UUID crossingId, String target, Phase phase) {
            this.scope = requireScope(scope);
            this.phase = Objects.requireNonNull(phase);
            if (epoch < 0 || inputSeq < -1 || (phase == Phase.READY) != (crossingId == null && target == null)
                || (phase != Phase.READY && (crossingId == null || target == null)))
                throw new IllegalArgumentException("Invalid player authority state");
            this.target = target == null ? null : requireScope(target);
            if ((phase == Phase.FENCED || phase == Phase.PREPARED) && scope.equals(target)
                || (phase == Phase.COMMITTED || phase == Phase.RECOVERING) && !scope.equals(target))
                throw new IllegalArgumentException("Invalid player authority destination");
            this.playerEpoch = epoch;
            this.lastInputSeq = inputSeq;
            this.crossingId = crossingId;
        }

        public PlayerAuthority fence(UUID crossing, String destination, long finalInputSeq) {
            if (phase != Phase.READY || finalInputSeq < lastInputSeq) throw new IllegalStateException("Stale player input fence");
            return new PlayerAuthority(scope, playerEpoch, finalInputSeq, crossing, destination, Phase.FENCED);
        }

        public PlayerAuthority prepare(UUID crossing) {
            require(crossing, Phase.FENCED);
            return new PlayerAuthority(scope, playerEpoch, lastInputSeq, crossing, target, Phase.PREPARED);
        }

        public PlayerAuthority commit(UUID crossing) {
            require(crossing, Phase.PREPARED);
            return new PlayerAuthority(target, Math.addExact(playerEpoch, 1), lastInputSeq, crossing, target, Phase.COMMITTED);
        }

        /** The intermediate states exist in memory only when both native endpoints supplied proofs. */
        public PlayerAuthority commitPrepared(UUID crossing, String destination, long finalInputSeq) {
            return fence(crossing, destination, finalInputSeq).prepare(crossing).commit(crossing);
        }

        public PlayerAuthority recover(UUID crossing) {
            require(crossing, Phase.COMMITTED);
            return new PlayerAuthority(scope, playerEpoch, lastInputSeq, crossing, target, Phase.RECOVERING);
        }

        public PlayerAuthority resume(UUID crossing, long firstNewInputSeq) {
            if (firstNewInputSeq <= lastInputSeq) throw new IllegalStateException("Player input did not pass the fence");
            require(crossing, phase == Phase.RECOVERING ? Phase.RECOVERING : Phase.COMMITTED);
            return ready(scope, playerEpoch, firstNewInputSeq);
        }

        public PlayerAuthority abort(UUID crossing) {
            require(crossing, phase == Phase.PREPARED ? Phase.PREPARED : Phase.FENCED);
            return ready(scope, playerEpoch, lastInputSeq);
        }

        public boolean accepts(String scope, long epoch, long inputSeq) {
            return (phase == Phase.READY || phase == Phase.COMMITTED || phase == Phase.RECOVERING)
                && this.scope.equals(scope) && epoch == playerEpoch && inputSeq > lastInputSeq;
        }

        private void require(UUID crossing, Phase expected) {
            if (phase != expected || !Objects.equals(crossingId, crossing)) throw new IllegalStateException("Stale player crossing");
        }
    }

    private ZoneProtocol() {}
}
