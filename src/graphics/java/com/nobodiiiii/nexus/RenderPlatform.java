package com.nobodiiiii.nexus;

/**
 * Native client rendering, windowing and presentation platform contract.
 * Completely separated from SessionPlatform so world/session logic never depends on OS windows or GPU state.
 */
interface RenderPlatform extends ZoneWindowHandoff.ViewAccess {
    RenderPlatform NONE = new RenderPlatform() {
        @Override public void wake() {}
        @Override public int visible() { return 0; }
        @Override public void restoreWindow() {}
        @Override public boolean follow(ZoneWindowHandoff.Restore bounds) { return false; }
        @Override public ZoneWindowHandoff.Restore bounds() { return null; }
        @Override public boolean matchesLanding(ZoneLandingFrame frame) { return false; }
        @Override public boolean swapLanding() { return false; }
        @Override public ZoneWindowHandoff.Held held() { return null; }
        @Override public void arrived(ZoneWindowHandoff.Held held) {}
        @Override public ZoneWindowHandoff.ViewOptions viewOptions() { return new ZoneWindowHandoff.ViewOptions(70, false, 1); }
        @Override public void applyViewOptions(ZoneWindowHandoff.ViewOptions view) {}
    };

    void wake();
    /** Called on the client thread, only for visible map tiles. */
    default ZoneMapSurface.Column mapColumn(int cx, int cz) { return null; }
    int visible();
    void restoreWindow();
    boolean follow(ZoneWindowHandoff.Restore bounds);
    ZoneWindowHandoff.Restore bounds();
    default boolean fullscreen() { return bounds() != null; }
    /** Window library's actual monitor binding, independent of Minecraft's fullscreen option. */
    default String windowMode() { return "unknown"; }
    boolean matchesLanding(ZoneLandingFrame frame);
    /** Swap only the native buffers. Never poll input or reapply a display mode here. */
    boolean swapLanding();
    ZoneWindowHandoff.Held held();
    void arrived(ZoneWindowHandoff.Held held);
    /** False while the native event queue has not caught up with foreground activation. */
    default boolean captureMouse() { return true; }
    default boolean foreground() { return true; }
    default void onSessionDetach() {}
}
