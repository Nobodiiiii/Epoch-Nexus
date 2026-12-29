package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.*;
import org.lwjgl.opengl.*;

public final class AuditDisplay {
    private static Pbuffer parent;

    public static FrameWorker open(String api) throws Exception {
        parent = new Pbuffer(1, 1, new PixelFormat().withDepthBits(24), (Drawable)null);
        parent.makeCurrent();
        RenderGl.api = new ClassicGl();
        return new Lwjgl2Worker(parent);
    }

    public static void close() { parent.destroy(); }
}
