package com.nobodiiiii.nexus.runtime;

import java.io.IOException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** OS identities for local authentication, distinct from Minecraft player identities. */
public final class ProcessAccess {
    private ProcessAccess() {}

    /** The portable loader supplies a native implementation only on Java 8. */
    public static void bindNative(IntSupplier pid, LongSupplier started, BiPredicate<Integer, Long> matches) {}

    public static int pid() { return Math.toIntExact(ProcessHandle.current().pid()); }
    public static long started() { return ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli(); }
    static String account() throws IOException {
        return ProcessHandle.current().info().user().orElseThrow(() -> new IOException("Missing relay user"));
    }

    public static BooleanSupplier watch(int pid, long started) {
        if (pid <= 0 || started <= 0) return null;
        var process = ProcessHandle.of(pid).orElse(null);
        if (process == null || !process.isAlive()) return null;
        var info = process.info();
        if (info.user().isEmpty() || !info.user().equals(ProcessHandle.current().info().user()) ||
            info.startInstant().map(t -> t.toEpochMilli() != started).orElse(true)) return null;
        return process::isAlive;
    }
}
