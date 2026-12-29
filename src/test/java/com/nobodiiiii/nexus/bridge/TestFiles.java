package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

public final class TestFiles {
    private TestFiles() {}

    public static void deleteTree(Path root) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try { deleteSnapshot(root); return; }
            catch (DirectoryNotEmptyException lateFile) {
                if (attempt == 20) throw lateFile;
                pause(lateFile);
            }
        }
    }

    private static void deleteSnapshot(Path root) throws IOException {
        List<Path> paths;
        try (Stream<Path> entries = Files.walk(root)) {
            paths = entries.sorted(Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList());
        }
        for (Path path : paths) {
            for (int attempt = 0; ; attempt++) {
                try {
                    Files.deleteIfExists(path);
                    break;
                } catch (DirectoryNotEmptyException lateFile) {
                    throw lateFile; // A final status write can add new paths after the walk.
                } catch (FileSystemException busy) {
                    // Windows can finish releasing a file handle shortly after deletion or process exit.
                    if (attempt == 20 || !System.getProperty("os.name").startsWith("Windows")) throw busy;
                    pause(busy);
                }
            }
        }
    }

    private static void pause(IOException failure) throws IOException {
        try { Thread.sleep(25); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure.addSuppressed(interrupted);
            throw failure;
        }
    }
}
