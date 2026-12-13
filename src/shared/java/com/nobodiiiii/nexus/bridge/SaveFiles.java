package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.*;

/** Finish a temporary save, with bounded retries for Windows file sharing conflicts. */
public final class SaveFiles {
    private SaveFiles() {}

    public static void replace(Path temporary, Path target) throws IOException {
        replace(temporary, target, true);
    }

    public static void replace(Path temporary, Path target, boolean requireAtomic) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException error) {
                    if (requireAtomic) throw error;
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException error) {
                if (attempt == 2) throw error;
                try { Thread.sleep(25L * (attempt + 1)); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw new IOException("Interrupted while saving " + target, interrupted);
                }
            }
        }
    }
}
