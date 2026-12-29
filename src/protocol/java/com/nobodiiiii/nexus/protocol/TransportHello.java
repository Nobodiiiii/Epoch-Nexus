package com.nobodiiiii.nexus.protocol;

/** GPU offer on the authenticated frame-control link. */
public final class TransportHello {
    /** GPU layout generation shared by TCP offers and SHM SCENE notices. */
    public static final int FRAME_VERSION = 5;

    public enum Backend {
        EXT(1), WGL(2);

        public final int mask;
        Backend(int mask) { this.mask = mask; }
    }

    private static final int BACKENDS = Backend.EXT.mask | Backend.WGL.mask;
    public final int controlVersion, frameVersion, backendMask, frameBudget;

    public TransportHello(int controlVersion, int frameVersion, int backendMask, int frameBudget) {
        if (controlVersion < 1 || controlVersion > 0xffff || frameVersion < 1 || frameVersion > 0xffff
            || (backendMask & ~BACKENDS) != 0 || frameBudget < 1 || frameBudget > FrameLayout.MAX_FRAME_BYTES)
            throw new IllegalArgumentException("Invalid GPU frame offer");
        this.controlVersion = controlVersion;
        this.frameVersion = frameVersion;
        this.backendMask = backendMask;
        this.frameBudget = frameBudget;
    }
}
