package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.*;
import org.lwjgl.opengl.GL;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLVideo.*;
import static org.lwjgl.sdl.SDLError.SDL_GetError;

/** An unshown SDL3 GL owner without GLFW on its classpath. */
public final class AuditDisplay {
    private static long parent, context;
    public static FrameWorker open(String api) throws Exception {
        if (api.equals("angelica")) {
            openContext("core");
            return (FrameWorker) Class.forName("com.nobodiiiii.nexus.GtnhWorkerAudit").getMethod("worker").invoke(null);
        }
        openContext(api);
        return new WglWorker();
    }
    public static void openContext(String api) {
        if (!SDL_Init(SDL_INIT_VIDEO)) throw new AssertionError(SDL_GetError());
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, api.equals("core") ?
            SDL_GL_CONTEXT_PROFILE_CORE : SDL_GL_CONTEXT_PROFILE_COMPATIBILITY);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION,3);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION,3);
        parent = SDL_CreateWindow("Epoch Nexus offscreen test", 2, 2, SDL_WINDOW_OPENGL | SDL_WINDOW_HIDDEN);
        if (parent == 0) throw new AssertionError(SDL_GetError());
        context = SDL_GL_CreateContext(parent);
        if (context == 0 || !SDL_GL_MakeCurrent(parent,context)) throw new AssertionError(SDL_GetError());
        GL.createCapabilities();
    }
    public static void close() {
        GL.setCapabilities(null);
        SDL_GL_DestroyContext(context);
        SDL_DestroyWindow(parent);
        SDL_Quit();
    }
}
