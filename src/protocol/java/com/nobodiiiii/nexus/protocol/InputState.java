package com.nobodiiiii.nexus.protocol;

/** A coalescible held-state sample with cumulative relative motion. */
public final class InputState {
    public final long playerEpoch, inputSeq, heldMask, scroll;
    public final double mouseX, mouseY;

    public InputState(long playerEpoch, long inputSeq, long heldMask, double mouseX, double mouseY, long scroll) {
        if (playerEpoch < 1 || inputSeq < 1 || !Double.isFinite(mouseX) || !Double.isFinite(mouseY))
            throw new IllegalArgumentException("Invalid input state");
        this.playerEpoch = playerEpoch;
        this.inputSeq = inputSeq;
        this.heldMask = heldMask;
        this.mouseX = mouseX;
        this.mouseY = mouseY;
        this.scroll = scroll;
    }
}
