package com.nobodiiiii.nexus.gpu;

import java.lang.reflect.Method;
import java.nio.IntBuffer;
import org.lwjgl.opengl.WGL;

/** Shares the current Win32 GL context without depending on the launcher's GLFW/SDL window API. */
public final class WglWorker extends Lwjgl3Worker {
    private final long dc, context;

    public WglWorker() {
        long owner = (long)CURRENT.call();
        dc = WGL.wglGetCurrentDC();
        if (owner == 0 || dc == 0) throw new IllegalStateException("No Win32 OpenGL context on render thread");
        context = (long)CREATE.call(dc);
        if (context == 0 || !(boolean)SHARE.call(owner,context)) {
            if (context != 0) DELETE.call(context);
            throw new IllegalStateException("Win32 OpenGL texture sharing unavailable");
        }
    }

    @Override protected void current(boolean bind) {
        if (!(boolean)BIND.call(bind ? dc : 0L,bind ? context : 0L))
            throw new IllegalStateException("Offscreen WGL context switch failed");
    }
    @Override public void destroy() { DELETE.call(context); }

    // LWJGL 3.4 added an optional leading Win32 error output to the generated WGL wrappers.
    // Resolve only the five context lifetime calls. Frame submission and fences are direct calls.
    private static final Entry CURRENT = new Entry("wglGetCurrentContext",0);
    private static final Entry CREATE = new Entry("wglCreateContext",1);
    private static final Entry BIND = new Entry("wglMakeCurrent",2);
    private static final Entry SHARE = new Entry("wglShareLists",2);
    private static final Entry DELETE = new Entry("wglDeleteContext",1);

    private static final class Entry {
        final Method method;
        Entry(String name, int handles) {
            try {
                Class<?>[] parameters = new Class<?>[handles];
                java.util.Arrays.fill(parameters,long.class);
                Method match;
                try { match = WGL.class.getMethod(name,parameters); }
                catch (NoSuchMethodException newer) {
                    Class<?>[] withError = new Class<?>[handles+1];
                    withError[0] = IntBuffer.class;
                    System.arraycopy(parameters,0,withError,1,handles);
                    match = WGL.class.getMethod(name,withError);
                }
                method = match;
            } catch (ReflectiveOperationException missing) { throw new IllegalStateException("Missing LWJGL "+name,missing); }
        }
        Object call(Object... handles) {
            try {
                if (method.getParameterCount() == handles.length) return method.invoke(null,handles);
                Object[] values = new Object[handles.length+1];
                System.arraycopy(handles,0,values,1,handles.length);
                return method.invoke(null,values);
            } catch (ReflectiveOperationException failed) { throw new IllegalStateException(method.getName(),failed); }
        }
    }
}
