package com.nobodiiiii.nexus.protocol;

import java.util.Objects;

/** An ordered press or release retained when held snapshots coalesce. */
public final class InputEdge {
    public enum Action {
        PRESS(1), RELEASE(2);

        final int code;
        Action(int code) { this.code = code; }

        static Action read(int code) {
            for (Action action : values()) if (action.code == code) return action;
            throw new IllegalArgumentException("Unknown input edge action");
        }
    }

    public final long playerEpoch, inputSeq;
    public final int binding;
    public final Action action;

    public InputEdge(long playerEpoch, long inputSeq, int binding, Action action) {
        if (playerEpoch < 1 || inputSeq < 1 || binding < 0 || binding >= Long.SIZE)
            throw new IllegalArgumentException("Invalid input edge");
        this.playerEpoch = playerEpoch;
        this.inputSeq = inputSeq;
        this.binding = binding;
        this.action = Objects.requireNonNull(action);
    }
}
