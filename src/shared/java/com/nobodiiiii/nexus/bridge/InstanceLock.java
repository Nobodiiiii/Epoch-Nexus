package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** A running adapter owns byte zero of its original profile's lock for the JVM lifetime. */
public final class InstanceLock implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;
    private final InstanceIdentity identity;

    private InstanceLock(FileChannel channel, FileLock lock, InstanceIdentity identity) {
        this.identity = identity;
        this.channel = channel;
        this.lock = lock;
    }

    public String id() { return identity.id; }

    public static InstanceLock acquire(Path game, String version) throws IOException {
        return acquire(game, version, InstanceIdentity.registryDirectory());
    }

    static InstanceLock acquire(Path game, String version, Path registry) throws IOException {
        Path file = lockFile(game);
        Files.createDirectories(file.getParent());
        if (!file.getParent().toRealPath().equals(file.getParent()))
            throw new IOException("Epoch Nexus instance lock directory redirects outside its profile");
        FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock = tryLock(channel);
            if (lock == null) throw new IOException("Epoch Nexus instance is already running: " + game);
            ByteBuffer pid = ByteBuffer.allocate(Long.BYTES).putLong(ProcessHandle.current().pid()).flip();
            channel.position(1);
            while (pid.hasRemaining()) channel.write(pid);
            channel.force(false);
            return new InstanceLock(channel, lock, InstanceIdentity.acquire(game, version, registry));
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    /** Zero means free, -1 means occupied before a PID could be published. */
    public static long owner(Path game) throws IOException {
        Path file = lockFile(game);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return 0;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            try (FileLock lock = tryLock(channel)) {
                if (lock != null) return 0;
            }
            ByteBuffer pid = ByteBuffer.allocate(Long.BYTES);
            channel.position(1);
            while (pid.hasRemaining() && channel.read(pid) > 0) {}
            return pid.hasRemaining() ? -1 : pid.flip().getLong();
        }
    }

    private static Path lockFile(Path game) throws IOException {
        return game.toRealPath().resolve("nexus/instance.lock");
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock(0, 1, false);
        } catch (OverlappingFileLockException occupied) {
            return null;
        }
    }

    @Override public void close() throws IOException {
        try (channel; lock; identity) {}
    }
}
