package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import net.minecraft.server.MinecraftServer;

/**
 * LaunchWrapper FML keeps exceptions thrown by mod event listeners for the
 * life of the process. Abort outside the event bus, on this startup's own
 * server thread, before vanilla can publish a successful start.
 */
public final class LegacyStartup {
    private static final ThreadLocal<LegacyStartup> OPENING = new ThreadLocal<>();
    private final Object server;
    private Runnable abort;

    private LegacyStartup(Object server) { this.server = server; }

    public static void begin(Object server) {
        OPENING.set(new LegacyStartup(server));
    }

    static void attach(MinecraftServer server,Runnable abort) {
        attach(server,abort,()->{});
    }

    static void attach(MinecraftServer server,Runnable abort,Runnable ready) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null) return;
        try {
            runtime.start(server);
            ready.run();
        }
        catch (IllegalStateException failed) {
            if (runtime.server!=null && runtime.server.server==server) runtime.stop();
            // Never swallow an attach failure when the return hook isn't armed.
            if (!refuse(server,abort)) throw failed;
            if (!AutoRuntime.managed()) {
                Throwable cause = failed.getCause()==null ? failed : failed.getCause();
                runtime.execute(() -> LegacyControls.refused(runtime.mc,String.valueOf(cause.getMessage())));
            }
        }
    }

    static boolean refuse(Object server,Runnable abort) {
        LegacyStartup pending = OPENING.get();
        if (pending == null || pending.server != server || abort == null) return false;
        pending.abort = abort;
        return true;
    }

    /** The native StartupQuery abort throws a dedicated, server-handled signal. */
    public static boolean finish(boolean original,Object server) {
        LegacyStartup pending = OPENING.get();
        if (pending == null || pending.server != server) return original;
        OPENING.remove();
        if (pending.abort == null) return original;
        pending.abort.run();
        return false;
    }
}
