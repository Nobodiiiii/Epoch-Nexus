package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.runtime.ProcessAccess;
import com.nobodiiiii.nexus.compat.Java8;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.stream.Stream;

/** Exercises the exact portable class files and the Gson used by the active Java 8 client. */
public final class PortableAudit {
    public static void main(String[] args) throws Throwable {
        Path root = Paths.get(args[0]);
        Path home = Files.createDirectories(Paths.get(args[1]));
        GpuBridgeLoader.Result load = GpuBridgeLoader.load(home, true);
        if (!load.available()) throw new AssertionError(load.detail());
        if (!NativeGpuBridge.sameUserProcess(ProcessAccess.pid(), ProcessAccess.started()) ||
             NativeGpuBridge.sameUserProcess(ProcessAccess.pid(), ProcessAccess.started() + 1))
            throw new AssertionError("Local process identity");
        Java8.Crc32c checksum = new Java8.Crc32c();
        checksum.update("123456789".getBytes(StandardCharsets.US_ASCII));
        if (checksum.getValue() != 0xe3069283L) throw new AssertionError("Journal CRC32C");
        int count = 0;
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path file : (Iterable<Path>) stream.filter(p -> p.toString().endsWith(".class"))::iterator) {
                String name = root.relativize(file).toString().replace(File.separatorChar, '.');
                Class<?> type = Class.forName(name.substring(0, name.length() - 6), false, PortableAudit.class.getClassLoader());
                type.getDeclaredConstructors();
                type.getDeclaredMethods();
                type.getDeclaredFields();
                count++;
            }
        }
        if (count == 0) throw new AssertionError("No portable classes");
        LegacyKeysAudit.main(new String[0]);
        LegacyPairingAudit.main(new String[0]);
        System.out.println("PASS Java " + System.getProperty("java.version") + " verified " + count + " classes, process identity, CRC32C");
    }
}
