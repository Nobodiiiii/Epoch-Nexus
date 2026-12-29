package com.nobodiiiii.nexus.runtime;

import com.sun.security.auth.module.NTSystem;
import java.io.IOException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Legacy Win64 builds use the same signed-in account and process birth time as the modern launcher. */
public final class ProcessAccess {
    private record IdentityApi(IntSupplier pid, LongSupplier started, BiPredicate<Integer, Long> matches) {}
    private static volatile IdentityApi api;

    private ProcessAccess() {}

    // Java 8 lacks ProcessHandle. The loader supplies OS identity, not any GL/GPU capability.
    public static synchronized void bindNative(IntSupplier pid, LongSupplier started, BiPredicate<Integer, Long> matches) {
        if (api != null) throw new IllegalStateException("Native process identity is already installed");
        api = new IdentityApi(pid, started, matches);
    }

    private static IdentityApi nativeApi() {
        var ready = api;
        if (ready == null) throw new IllegalStateException("Native process identity is not installed");
        return ready;
    }

    public static int pid() { return nativeApi().pid.getAsInt(); }
    public static long started() { return nativeApi().started.getAsLong(); }
    static String account() throws IOException {
        NTSystem user = new NTSystem();
        if (user.getName() == null || user.getDomain() == null) throw new IOException("Missing relay user");
        return user.getDomain() + "\\" + user.getName();
    }

    public static BooleanSupplier watch(int pid, long started) {
        if (pid <= 0 || started <= 0) return null;
        var matches = nativeApi().matches;
        if (!matches.test(pid, started)) return null;
        return new BooleanSupplier() {
            // The completion loop polls at sub-millisecond intervals. Only repeat the OS check on a coarse clock.
            private long last = System.nanoTime();
            private boolean live = true;

            @Override public synchronized boolean getAsBoolean() {
                long now = System.nanoTime();
                if (live && now - last >= 200_000_000L) {
                    last = now;
                    live = matches.test(pid, started);
                }
                return live;
            }
        };
    }
}
