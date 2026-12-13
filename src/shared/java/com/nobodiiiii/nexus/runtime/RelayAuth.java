package com.nobodiiiii.nexus.runtime;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.*;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Per-listener bootstrap credential. The local OS account and its mods form the trust boundary. */
final class RelayAuth implements AutoCloseable {
    static final class Rejected extends IOException {
        Rejected() { super("Incorrect relay proof or revoked session"); }
    }
    private static final int KEY_BYTES = 32;
    private static final int HELLO_BYTES = 28 + KEY_BYTES;
    private final Path path;
    final byte[] key;

    private RelayAuth(Path path, byte[] key) {
        this.path = path;
        this.key = key;
    }

    private static Path path(int port) throws IOException {
        String local = System.getenv("LOCALAPPDATA");
        Path base = Path.of(local != null ? local : System.getProperty("user.home")).toAbsolutePath().normalize();
        Path folder = base.resolve("Nexus");
        if (!base.equals(base.toRealPath())) throw new IOException("Redirected Epoch Nexus relay home");
        return folder.resolve("relay-" + port + ".key");
    }

    private static UserPrincipal account() throws IOException {
        String user = ProcessHandle.current().info().user().orElseThrow(() -> new IOException("Missing relay user"));
        return FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(user);
    }

    private static void check(Path path, boolean file) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (attrs.isOther() || attrs.isSymbolicLink() || !path.equals(path.toRealPath())
            || (file ? !attrs.isRegularFile() || attrs.size() != KEY_BYTES : !attrs.isDirectory())
            || !Files.getOwner(path, NOFOLLOW_LINKS).equals(account()))
            throw new IOException("Invalid local relay credential location");
    }

    static RelayAuth publish(int port) throws IOException {
        Path file = path(port);
        Path folder = file.getParent();
        try { Files.createDirectory(folder); } catch (FileAlreadyExistsException existing) { /* Verify below. */ }
        check(folder, false);
        FileAttribute<?> permissions;
        if (Files.getFileAttributeView(folder, AclFileAttributeView.class) != null) {
            var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(account())
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
            permissions = new FileAttribute<List<AclEntry>>() {
                public String name() { return "acl:acl"; }
                public List<AclEntry> value() { return List.of(entry); }
            };
        } else permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        byte[] key = LoopbackHub.secret();
        Path stage = Files.createTempFile(folder, "relay-", ".tmp", permissions);
        try {
            Files.write(stage, key, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
            check(stage, true);
            Files.move(stage, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return new RelayAuth(file, key);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    static byte[] readKey(int port) throws IOException {
        Path file = path(port);
        check(file.getParent(), false);
        check(file, true);
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] key = input.readNBytes(KEY_BYTES + 1);
            if (key.length != KEY_BYTES) throw new IOException("Invalid local relay credential");
            return key;
        }
    }

    @Override public void close() {
        try { Files.deleteIfExists(path); }
        catch (IOException ignored) { /* The next listener atomically replaces the unused credential. */ }
        Arrays.fill(key, (byte) 0);
    }

    private static byte[] hello() {
        var local = LoopbackHub.Peer.LOCAL;
        return ByteBuffer.allocate(HELLO_BYTES).putInt(local.pid()).putLong(local.started())
            .putLong(local.process().getMostSignificantBits()).putLong(local.process().getLeastSignificantBits())
            .put(LoopbackHub.secret()).array();
    }

    private static LoopbackHub.Peer peer(byte[] data, LoopbackHub.Peer expected) throws IOException {
        var in = ByteBuffer.wrap(data);
        var peer = new LoopbackHub.Peer(in.getInt(), in.getLong(), new UUID(in.getLong(), in.getLong()));
        if (expected != null ? !expected.equals(peer) : !peer.live()) throw new IOException("Unexpected relay process");
        return peer;
    }

    private static byte[] mac(byte[] key, int type, int port, byte[] client, byte[] server, int role) throws IOException {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((byte) LoopbackHub.PROTOCOL);
            mac.update((byte) type);
            mac.update((byte) (port >>> 8));
            mac.update((byte) port);
            mac.update(client);
            mac.update(server);
            mac.update((byte) role);
            return mac.doFinal();
        } catch (GeneralSecurityException failed) { throw new IOException("Relay authentication unavailable", failed); }
    }

    // A separate domain and fresh 256-bit salt per approval keep the lease key off the wire.
    static byte[] leaseKey(byte[] bootstrap, int port, byte[] proof, byte[] salt) throws IOException {
        return mac(bootstrap, 0, port, proof, salt, 3);
    }

    // Both nonces and process identities are covered by each proof. No request or grant is sent
    // until the opposite role has proved possession of the bootstrap key or selected lease.
    static LoopbackHub.Peer client(Socket socket, DataInputStream in, DataOutputStream out, int type,
                                    byte[] key, LoopbackHub.Peer expected) throws IOException {
        byte[] client = hello();
        out.writeByte(LoopbackHub.PROTOCOL);
        out.writeByte(type);
        out.write(client);
        out.flush();
        if (in.readUnsignedByte() != LoopbackHub.PROTOCOL) throw new Rejected();
        byte[] server = new byte[HELLO_BYTES];
        in.readFully(server);
        if (!MessageDigest.isEqual(mac(key, type, socket.getLocalPort(), client, server, 1), in.readNBytes(KEY_BYTES)))
            throw new Rejected();
        var remote = peer(server, expected);
        out.write(mac(key, type, socket.getLocalPort(), client, server, 2));
        out.flush();
        return remote;
    }

    static LoopbackHub.Peer server(Socket socket, DataInputStream in, DataOutputStream out, int type,
                                    byte[] key, LoopbackHub.Peer expected, long deadline) throws IOException {
        byte[] client = LoopbackHub.readBytes(socket, in, HELLO_BYTES, deadline);
        if (key == null) {
            // A revoked lease is final. EOF alone would look like a transient idle terrain socket.
            out.writeByte(0);
            out.flush();
            return null;
        }
        byte[] server = hello();
        out.writeByte(LoopbackHub.PROTOCOL);
        out.write(server);
        out.write(mac(key, type, socket.getPort(), client, server, 1));
        out.flush();
        if (!MessageDigest.isEqual(mac(key, type, socket.getPort(), client, server, 2),
                LoopbackHub.readBytes(socket, in, KEY_BYTES, deadline))) throw new IOException("Invalid relay client proof");
        return peer(client, expected);
    }
}
