package com.nobodiiiii.nexus.gpu;

import java.lang.reflect.Method;

/** The WGL worker shares textures, but its framebuffer bindings belong to its own GL context. */
public final class AngelicaWorker implements FrameWorker {
    private final Method enter, exit;
    private final WglWorker worker;
    private boolean entered;

    public AngelicaWorker() throws ReflectiveOperationException {
        // Angelica redirects the transport's GL calls too. Without a worker scope, ctx()
        // falls back to the game's state and may skip a bind in the wrong context.
        Class<?> glsm = Class.forName("com.gtnewhorizons.angelica.glsm.GLStateManager");
        enter = glsm.getDeclaredMethod("enterWorkerContext");
        exit = glsm.getDeclaredMethod("exitWorkerContext");
        enter.setAccessible(true);
        exit.setAccessible(true);
        worker = new WglWorker();
    }

    @Override public void bind() throws Exception {
        worker.bind();
        try {
            enter.invoke(null);
            entered = true;
        } finally {
            if (!entered) worker.release();
        }
    }

    @Override public void release() throws Exception {
        if (!entered) return;
        try {
            exit.invoke(null);
        } finally {
            entered = false;
            worker.release();
        }
    }

    @Override public Fence insert() { return worker.insert(); }
    @Override public void destroy() { worker.destroy(); }
}
