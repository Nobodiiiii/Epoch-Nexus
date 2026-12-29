package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.*;
import org.lwjgl.opengl.GL;
import static org.lwjgl.glfw.GLFW.*;

public final class AuditDisplay {
    private static long parent;

    public static FrameWorker open(String api) {
        if (!glfwInit()) throw new AssertionError("GLFW unavailable");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_FOCUSED, GLFW_FALSE);
        parent = glfwCreateWindow(1,1,"Nexus legacy offscreen audit",0,0);
        if (parent == 0) throw new AssertionError("No hidden GL context");
        glfwMakeContextCurrent(parent);
        GL.createCapabilities();
        return !api.equals("glfw") ? new WglWorker() : new GlfwWorker(parent);
    }

    public static void close() { glfwDestroyWindow(parent); glfwTerminate(); }
}
