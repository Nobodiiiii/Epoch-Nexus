package com.nobodiiiii.nexus.gpu;

import static org.lwjgl.glfw.GLFW.*;

/** Only modern clients create worker contexts through a GLFW window. */
public final class GlfwWorker extends Lwjgl3Worker {
    private final long window;

    public GlfwWorker(long share) {
        if (share == 0) throw new IllegalArgumentException("Missing GLFW share window");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        window = glfwCreateWindow(1, 1, "Epoch Nexus GPU worker", 0, share);
        if (window == 0) throw new IllegalStateException("Offscreen GLFW context unavailable");
    }

    @Override protected void current(boolean bind) { glfwMakeContextCurrent(bind ? window : 0); }
    @Override public void destroy() { glfwDestroyWindow(window); }
}
