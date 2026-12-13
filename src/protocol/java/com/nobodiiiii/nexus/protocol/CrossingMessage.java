package com.nobodiiiii.nexus.protocol;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.UUID;

/** Bounded control message scoped to one crossing, with a stage-specific opaque payload. */
public final class CrossingMessage {
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;

    public enum Stage {
        PREPARE(1), SOURCE_SEALED(2), TARGET_PREPARED(3), COMMITTED_DURABLE(4), TARGET_APPLIED(5), CANCEL(6);

        final int code;
        Stage(int code) { this.code = code; }

        static Stage read(int code) {
            for (Stage stage : values()) if (stage.code == code) return stage;
            throw new IllegalArgumentException("Unknown crossing stage");
        }
    }

    public final Stage stage;
    public final UUID sessionId, crossingId;
    public final long playerEpoch, sourceScopeEpoch, targetScopeEpoch, borderRevision, finalInputSeq;
    private final byte[] payload;

    public CrossingMessage(Stage stage, UUID sessionId, UUID crossingId, long playerEpoch, long sourceScopeEpoch,
                           long targetScopeEpoch, long borderRevision, long finalInputSeq, byte[] payload) {
        if (playerEpoch < 1 || sourceScopeEpoch < 1 || targetScopeEpoch < 1 || borderRevision < 0 || finalInputSeq < 0
            || payload.length > MAX_PAYLOAD_BYTES)
            throw new IllegalArgumentException("Invalid crossing epochs, input sequence or payload budget");
        this.stage = Objects.requireNonNull(stage);
        this.sessionId = Objects.requireNonNull(sessionId);
        this.crossingId = Objects.requireNonNull(crossingId);
        this.playerEpoch = playerEpoch;
        this.sourceScopeEpoch = sourceScopeEpoch;
        this.targetScopeEpoch = targetScopeEpoch;
        this.borderRevision = borderRevision;
        this.finalInputSeq = finalInputSeq;
        this.payload = payload.clone();
    }

    public byte[] payload() { return payload.clone(); }
    int payloadLength() { return payload.length; }
    void writePayload(ByteBuffer out) { out.put(payload); }
}
