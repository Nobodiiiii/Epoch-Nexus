package com.nobodiiiii.nexus.runtime;

import com.google.gson.*;
import com.nobodiiiii.nexus.Features;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.bridge.GameVersion;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

public final class LoopbackHub implements AutoCloseable {
    // Decoupled session logic and render frame control channels require matching peers.
    public static final int PROTOCOL = 24, HANDSHAKE_BYTES = 4096, MAX_CONNECTIONS = 32;
    public static final int PAYLOAD_BYTES = 40 * 1024 * 1024;
    private static final int REGISTER = 1, RPC = 2, HANDOFF = 4, FRAME_CONTROL = 5, TERRAIN_RPC = 6, LEAVE = 7, BOX = 8, ENVIRONMENT = 9, SESSION_CONTROL = 10;
    private static final int CAPABILITIES = 11, MOUNT = 12, VISUALS = 13;
    private static final Set<String> TERRAIN_READS = Set.of("read", "revision", "revisions", "revisionChanges", "discarded", "zoneRootRead");
    public static final long PRESENCE_GRACE_NS = TimeUnit.SECONDS.toNanos(12);
    private static final SecureRandom RANDOM = new SecureRandom();

    public enum Status { MENU, WORLD, HIDDEN }

    public record Instance(String id, String version, String label, Status status, String loader) {
        public Instance(String id, String version, String label, Status status) {
            this(id, version, label, status, GameVersion.loaders(version).get(0));
        }

        public Instance {
            if (!id.matches("[A-Za-z0-9_.-]{1,128}") || !GameVersion.runnable(version)
                || !GameVersion.loaders(version).contains(loader) || label.isBlank() || label.length() > 128 || label.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Invalid local instance");
        }
    }

    public record Peer(int pid, long started, UUID process) {
        static final Peer LOCAL = new Peer(ProcessAccess.pid(), ProcessAccess.started(), ZoneHandoffControl.PROCESS);

        public boolean live() { return ProcessAccess.watch(pid, started) != null; }

        public boolean matchesGpu(int reportedPid, long fileTime) {
            return pid == reportedPid && fileTime / 10_000L - 11644473600000L == started;
        }
    }

    public record Lease(String instance, String session, byte[] token, JsonObject settings, Peer peer) {
        public Lease(String instance, String session, byte[] token, JsonObject settings) {
            this(instance, session, token, settings, Peer.LOCAL);
        }
        public Lease {
            token = token.clone();
            settings = settings.deepCopy();
        }
        @Override public byte[] token() { return token.clone(); }
        @Override public JsonObject settings() { return settings.deepCopy(); }
    }

    @FunctionalInterface
    public interface Handler {
        JsonElement call(Lease lease, String operation, JsonObject arguments, String request) throws IOException;
    }

    private volatile HandoffHandler handoff;
    private volatile FrameControlHandler frameControl;
    private volatile FrameControlHandler sessionControl;
    private volatile BoxHandler box;
    private volatile BoxHandler environment, visuals;
    private volatile BoxHandler capabilities;
    private volatile BoxHandler mount;

    @FunctionalInterface public interface BoxHandler {
        void connect(Lease lease, ZoneBoxLink link) throws IOException;
    }

    public void box(BoxHandler handler) { box = handler; }
    public void environment(BoxHandler handler) { environment = handler; }
    public void visuals(BoxHandler handler) { visuals = handler; }
    public void capabilities(BoxHandler handler) { capabilities = handler; }
    public void mount(BoxHandler handler) { mount = handler; }

    @FunctionalInterface
    public interface FrameControlHandler {
        void connect(Lease lease, FrameControl link) throws IOException;
    }

    @FunctionalInterface
    public interface HandoffHandler {
        Consumer<ZoneHandoffControl.Message> connect(Lease lease, UUID process, ZoneHandoffControl.Link link) throws IOException;
    }

    public record HandoffPeer(UUID process, ZoneHandoffControl.Link link) {}

    public void handoff(HandoffHandler handler) { handoff = handler; }
    public void frameControl(FrameControlHandler handler) { frameControl = handler; }
    public void sessionControl(FrameControlHandler handler) { sessionControl = handler; }

    private record Presence(Instance info, byte[] proof, Peer peer, long lastSeen) {}
    private record AccessCheck(Presence target, JsonObject request, CompletableFuture<Boolean> result) {}
    private AccessCheck pending, checked;

    /** The standby client only adopts a grant matching its last successful, short-lived preflight. */
    public static final class Standby {
        private Peer host;
        private String session;
        private JsonObject request;
        private long checkedAt;

        private void remember(Peer host, String session, JsonObject request) {
            this.host = host;
            this.session = session;
            this.request = request.deepCopy();
            checkedAt = System.nanoTime();
        }

        public boolean ready() {
            return request != null && System.nanoTime() - checkedAt < TimeUnit.MINUTES.toNanos(3);
        }

        private void consume(Lease lease) throws IOException {
            boolean valid = ready() && lease.peer.equals(host) && lease.session.equals(session)
                && request.has("boxNative") == lease.settings.has("boxNative")
                && lease.settings.entrySet().containsAll(request.entrySet());
            request = null;
            if (!valid) throw new IOException("Local grant did not match the checked session and save");
            ZoneAccess.preflight(lease.settings);
        }
    }

    private final ServerSocket server;
    private final RelayAuth auth;
    private final Map<String, Presence> instances = new LinkedHashMap<>();
    private final Set<Socket> connections = new HashSet<>();
    private final Map<Socket, Lease> authenticated = new HashMap<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(MAX_CONNECTIONS, task -> daemon(task, "Epoch Nexus relay worker"));
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Handler handler;
    private final String version, session;
    private volatile Lease approved;
    private byte[] leaseSalt;
    private String withdrawn;

    public LoopbackHub(String version, String session, Handler handler) throws IOException {
        this.version = version;
        this.session = session;
        this.handler = handler;
        server = new ServerSocket();
        try {
            server.setReuseAddress(false);
            server.bind(address(port()), MAX_CONNECTIONS);
            auth = RelayAuth.publish(server.getLocalPort());
        } catch (IOException | RuntimeException failure) {
            server.close();
            throw failure;
        }
        daemon(this::accept, "Epoch Nexus loopback relay").start();
    }

    public static int port() {
        int port = Integer.getInteger("nexus.hubPort", 49310);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid nexus.hubPort");
        return port;
    }

    private static InetSocketAddress address(int port) throws UnknownHostException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        if (loopback instanceof Inet6Address) loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        return new InetSocketAddress(loopback, port);
    }

    public static byte[] secret() {
        byte[] token = new byte[32];
        RANDOM.nextBytes(token);
        return token;
    }

    public synchronized List<Instance> instances() {
        expire();
        return instances.values().stream().map(Presence::info).toList();
    }

    /** Run on the coordinator worker, before the first manifest write or source seal. */
    public void preflight(String id, JsonObject request) throws IOException, InterruptedException {
        AccessCheck probe;
        synchronized (this) {
            expire();
            var target = instances.get(id);
            if (closed.get() || target == null || target.info.status != Status.MENU || pending != null || approved != null)
                throw new IOException("目标实例未在主菜单待命");
            checked = null;
            pending = probe = new AccessCheck(target, request.deepCopy(), new CompletableFuture<>());
        }
        try {
            if (!probe.result.get(8, TimeUnit.SECONDS))
                throw new IOException("客端无法读写时区存档。请检查目录、存档绑定和启动器沙箱的文件夹权限。");
            synchronized (this) { checked = probe; }
        } catch (TimeoutException | ExecutionException timeout) {
            throw new IOException("客端存档权限检查未完成，请检查实例版本和沙箱权限", timeout);
        } finally {
            synchronized (this) { pending = null; }
        }
    }

    public synchronized Lease approve(String id, JsonObject settings) throws IOException {
        expire();
        var presence = instances.get(id);
        if (closed.get() || approved != null || presence == null || presence.info.status != Status.MENU)
            throw new IOException("Selected instance is no longer waiting at its title screen");
        if (!presence.peer.live()) throw new IOException("Selected instance has exited");
        if (settings.has("preparedHandoff") && settings.has("scope")) {
            if (checked == null || !checked.target.peer.equals(presence.peer) || !id.equals(checked.target.info.id)
                || !MessageDigest.isEqual(checked.target.proof, presence.proof)
                || !settings.entrySet().containsAll(checked.request.entrySet()))
                throw new IOException("客端或时区存档已变化，请重新连接");
            checked = null;
        }
        leaseSalt = secret();
        Lease lease = new Lease(id, session,
            RelayAuth.leaseKey(auth.key, server.getLocalPort(), presence.proof, leaseSalt), settings, presence.peer);
        if (encode(grant(lease)).length > HANDSHAKE_BYTES - 4) throw new IOException("Local grant exceeds handshake budget");
        approved = lease;
        withdrawn = null;
        return lease;
    }

    /** A peer returning to the menu on its own must not be reopened by the reconnect timer. */
    public synchronized boolean canResume(String id) {
        expire();
        var entry = instances.get(id);
        return entry != null && entry.info.status == Status.MENU && !id.equals(withdrawn);
    }

    public synchronized void preventResume(Lease lease) {
        if (lease != null && approved == lease) withdrawn = lease.instance;
    }

    private synchronized boolean leave(Lease lease) {
        if (!active(lease)) return false;
        preventResume(lease);
        revoke();
        return true;
    }

    public synchronized boolean active(Lease lease) {
        expire();
        return lease != null && approved == lease;
    }

    public synchronized void revoke() {
        Lease previous = approved;
        approved = null;
        leaseSalt = null;
        checked = null;
        if (previous == null) return;
        synchronized (connections) {
            authenticated.forEach((socket, lease) -> {
                if (lease == previous) try { socket.close(); } catch (IOException ignored) {}
            });
        }
    }

    private void expire() {
        long now = System.nanoTime();
        instances.values().removeIf(entry -> now - entry.lastSeen > PRESENCE_GRACE_NS);
        if (approved != null && !instances.containsKey(approved.instance)) revoke();
    }

    private void accept() {
        while (!closed.get()) try {
            Socket socket = server.accept();
            synchronized (connections) {
                if (closed.get() || connections.size() >= MAX_CONNECTIONS || !socket.getInetAddress().isLoopbackAddress()) {
                    socket.close();
                    continue;
                }
                connections.add(socket);
                workers.execute(() -> handle(socket));
            }
        } catch (SocketException stopped) {
            return;
        } catch (IOException ignored) {
            if (closed.get()) return;
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(1500);
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            int protocol = in.readUnsignedByte(), type = in.readUnsignedByte();
            if (protocol != PROTOCOL) return;
            Lease selected = approved;
            if (type != REGISTER && type != LEAVE && type != FRAME_CONTROL && type != SESSION_CONTROL && type != HANDOFF && type != RPC
                    && type != TERRAIN_RPC && type != BOX && type != ENVIRONMENT && type != CAPABILITIES && type != MOUNT && type != VISUALS)
                return;
            Lease expected = type == REGISTER ? null : selected;
            byte[] channelKey = type == REGISTER ? auth.key : selected == null ? null : selected.token;
            var remote = RelayAuth.server(socket, in, out, type, channelKey, expected == null ? null : expected.peer, deadline);
            if (remote == null) return;
            JsonObject hello = read(socket, in, HANDSHAKE_BYTES - 6, deadline).getAsJsonObject();
            if (type == REGISTER) {
                register(socket, in, out, hello, remote);
                return;
            }
            Lease lease = authenticate(hello, selected);
            if (lease == null) return;
            if (type == LEAVE) {
                out.writeBoolean(leave(lease));
                out.flush();
                return;
            }
            synchronized (this) {
                if (approved != lease) return;
                synchronized (connections) { authenticated.put(socket, lease); }
            }
            if (type == BOX || type == ENVIRONMENT || type == CAPABILITIES || type==MOUNT || type==VISUALS) {
                var receiver = type == BOX ? box : type == CAPABILITIES ? capabilities
                    : type==MOUNT ? mount : type==VISUALS ? visuals : environment;
                if (receiver == null || !binaryGrant(lease, type)
                    || number(hello, "boxWire", 0) != ZoneBoxLink.VERSION) return;
                try (var link = new ZoneBoxLink(socket, in, out, string(lease.settings, "scope"),
                    type==CAPABILITIES ? hostArbitrates(lease) : null,type==MOUNT,() -> approved==lease)) {
                    if (type == CAPABILITIES) {
                        link.memory = CapabilityMemory.offer(socket, in, out, number(hello, "methods", -1), deadline);
                        if (approved != lease) return;
                    }
                    receiver.connect(lease, link);
                    out.writeByte(PROTOCOL);
                    out.flush();
                    socket.setSoTimeout(0);
                    link.read();
                }
            } else if (type == FRAME_CONTROL || type == SESSION_CONTROL) {
                FrameControlHandler handler = type == SESSION_CONTROL ? sessionControl : frameControl;
                if (handler == null) return;
                out.writeByte(PROTOCOL);
                out.flush();
                socket.setSoTimeout(0);
                String name = type == SESSION_CONTROL ? "Epoch Nexus session control writer" : "Epoch Nexus frame control writer";
                try (var link = new FrameControl(socket, in, out, lease, name, this)) {
                    handler.connect(lease, link);
                }
            } else if (type == HANDOFF) {
                HandoffHandler handler = handoff;
                if (handler == null || number(hello, "preparedHandoff", 0) != ZoneProtocol.PREPARED_HANDOFF
                    || number(lease.settings, "preparedHandoff", 0) != ZoneProtocol.PREPARED_HANDOFF) return;
                try (var link = new ZoneHandoffControl.Link(socket, in, out, () -> approved==lease)) {
                    var receiver = handler.connect(lease, remote.process(), link);
                    out.writeByte(PROTOCOL);
                    out.flush();
                    socket.setSoTimeout(0);
                    link.read(message -> {
                        if (active(lease)) receiver.accept(message);
                        else link.close();
                    });
                }
            } else if (type == RPC || type == TERRAIN_RPC) {
                out.writeByte(PROTOCOL);
                out.flush();
                do {
                    JsonObject frame = read(socket, in, PAYLOAD_BYTES, System.nanoTime() + TimeUnit.SECONDS.toNanos(10)).getAsJsonObject();
                    if (authenticate(frame, lease) != lease) return;
                    String operation = string(frame, "op");
                    if (type == TERRAIN_RPC && !TERRAIN_READS.contains(operation)) return;
                    JsonObject reply;
                    try {
                        JsonElement value = handler.call(lease, operation, frame.getAsJsonObject("args"), string(frame, "id"));
                        reply = object("ok", true, "value", value);
                    } catch (IOException | RuntimeException failed) {
                        reply = object("ok", false, "error", failed.getMessage(), "conflict",
                            failed instanceof com.nobodiiiii.nexus.bridge.WorldService.Conflict, "unavailable",
                            failed instanceof com.nobodiiiii.nexus.bridge.WorldService.Unavailable);
                    }
                    write(out, reply, PAYLOAD_BYTES);
                } while (type == TERRAIN_RPC && !closed.get());
            }
        } catch (IOException | RuntimeException ignored) {
            // Invalid local frames terminate the connection before dispatch.
        } finally {
            synchronized (connections) {
                connections.remove(socket);
                authenticated.remove(socket);
            }
        }
    }

    private void register(Socket socket, DataInputStream in, DataOutputStream out, JsonObject hello, Peer peer) throws IOException {
        if (!Features.PROFILE.equals(string(hello, "features"))) {
            String message = "Nexus 功能开关不一致，请让两个实例使用相同的 features.json 并重启。";
            write(out, object("featureError", message), HANDSHAKE_BYTES - 4);
            return;
        }
        AccessCheck probe;
        JsonObject reply;
        synchronized (this) {
            reply = register(hello, peer);
            probe = pending;
            if (probe != null && probe.target.peer.equals(peer) && probe.target.info.id.equals(string(hello, "instance"))
                && Status.MENU.name().equals(string(hello, "status"))
                && MessageDigest.isEqual(probe.target.proof, parseKey(string(hello, "proof")))) {
                reply.add("check", probe.request);
                reply.addProperty("session", session);
            } else probe = null;
        }
        write(out, reply, HANDSHAKE_BYTES - 4);
        if (probe != null) {
            socket.setSoTimeout(3000);
            probe.result.complete(in.readBoolean());
        }
    }

    private synchronized JsonObject register(JsonObject hello, Peer peer) throws IOException {
        expire();
        Instance info = new Instance(string(hello, "instance"), string(hello, "version"), string(hello, "label"),
            Status.valueOf(string(hello, "status")), string(hello, "loader"));
        byte[] proof = parseKey(string(hello, "proof"));
        Presence previous = instances.get(info.id);
        if (version.equals(info.version) || previous != null && (!previous.peer.equals(peer)
                || !MessageDigest.isEqual(previous.proof, proof) || !previous.info.version.equals(info.version)
                || !previous.info.loader.equals(info.loader))
            || previous == null && instances.size() >= MAX_CONNECTIONS) return new JsonObject();
        instances.put(info.id, new Presence(info, proof, peer, System.nanoTime()));
        return approved != null && approved.instance.equals(info.id) ? grant(approved) : new JsonObject();
    }

    private synchronized Lease authenticate(JsonObject hello, Lease lease) throws IOException {
        expire();
        if (lease != approved || !session.equals(string(hello, "session"))
            || !lease.instance.equals(string(hello, "instance"))) return null;
        Presence entry = instances.get(lease.instance);
        if (entry == null || !entry.peer.equals(lease.peer)) return null;
        instances.put(lease.instance, new Presence(entry.info, entry.proof, entry.peer, System.nanoTime()));
        return lease;
    }

    private JsonObject grant(Lease lease) {
        return object("session", lease.session, "salt", HexFormat.of().formatHex(leaseSalt), "settings", lease.settings);
    }

    public static Lease discover(Instance instance, byte[] proof) throws IOException {
        return discover(instance, proof, null);
    }

    public static Lease discover(Instance instance, byte[] proof, Standby standby) throws IOException {
        try (Socket socket = connect()) {
            var out = new DataOutputStream(socket.getOutputStream());
            var in = new DataInputStream(socket.getInputStream());
            byte[] key = RelayAuth.readKey(socket.getPort());
            var host = RelayAuth.client(socket, in, out, REGISTER, key, null);
            write(out, object("instance", instance.id, "version", instance.version, "label", instance.label,
                "status", instance.status.name(), "loader", instance.loader, "features", Features.PROFILE, "proof", HexFormat.of().formatHex(proof)), HANDSHAKE_BYTES - 6);
            JsonObject reply = read(socket, in, HANDSHAKE_BYTES - 4, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500)).getAsJsonObject();
            if (reply.has("featureError")) throw new IOException(string(reply, "featureError"));
            if (reply.has("check")) {
                boolean ok = false;
                try {
                    JsonObject request = reply.getAsJsonObject("check");
                    if (instance.status != Status.MENU) throw new IOException("Standby is no longer at the title screen");
                    ZoneAccess.preflight(request);
                    if (standby != null) standby.remember(host, string(reply, "session"), request);
                    ok = true;
                } catch (IOException | RuntimeException denied) { /* Return no paths or private profile details. */ }
                out.writeBoolean(ok);
                out.flush();
                return null;
            }
            if (reply.size() == 0) return null;
            byte[] token = RelayAuth.leaseKey(key, socket.getPort(), proof, parseKey(string(reply, "salt")));
            var lease = new Lease(instance.id, string(reply, "session"), token, reply.getAsJsonObject("settings"), host);
            if (standby != null) standby.consume(lease);
            return lease;
        }
    }

    public static JsonElement call(Lease lease, String operation, JsonObject arguments, String id) throws IOException {
        try (var connection = new RpcConnection(lease, RPC)) {
            return connection.call(operation, arguments, id);
        }
    }

    public static boolean withdraw(Lease lease) throws IOException {
        try (Socket socket = connect()) {
            var out = new DataOutputStream(socket.getOutputStream());
            var in = new DataInputStream(socket.getInputStream());
            RelayAuth.client(socket, in, out, LEAVE, lease.token, lease.peer);
            write(out, object("instance", lease.instance, "session", lease.session), HANDSHAKE_BYTES - 6);
            return in.readBoolean();
        } catch (EOFException | SocketException | RelayAuth.Rejected revoked) {
            return false;
        }
    }

    private static final class RpcConnection implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        private final Lease lease;

        RpcConnection(Lease lease, int type) throws IOException {
            this.lease = lease;
            socket = connect(type == TERRAIN_RPC ? 1000 : 250);
            try {
                in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                try { RelayAuth.client(socket, in, out, type, lease.token, lease.peer); }
                catch (RelayAuth.Rejected rejected) {
                    throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Epoch Nexus relay rejected the lease", rejected);
                }
                write(out, identity(), HANDSHAKE_BYTES - 6);
                if (in.readUnsignedByte() != PROTOCOL)
                    throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Epoch Nexus relay rejected the lease");
            } catch (IOException | RuntimeException failed) {
                close();
                throw failed;
            }
        }

        private JsonObject identity() { return object("instance", lease.instance, "session", lease.session); }

        JsonElement call(String operation, JsonObject arguments, String id) throws IOException {
            long seconds = operation.equals("zonePanelAction") ? 155 : 15;
            return call(operation, arguments, id, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
        }

        JsonElement call(String operation, JsonObject arguments, String id, long deadline) throws IOException {
            var identity = identity();
            identity.addProperty("op", operation);
            identity.addProperty("id", id);
            identity.add("args", arguments);
            write(out, identity, PAYLOAD_BYTES);
            JsonObject reply = read(socket, in, PAYLOAD_BYTES, deadline).getAsJsonObject();
            if (!flag(reply, "ok")) {
                if (flag(reply, "conflict")) throw new com.nobodiiiii.nexus.bridge.WorldService.Conflict(string(reply, "error"));
                if (flag(reply, "unavailable")) throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable(string(reply, "error"));
                if (operation.startsWith("zone")) throw new com.nobodiiiii.nexus.bridge.WorldService.Rejected(string(reply, "error"));
                throw new IOException(string(reply, "error", "Relay request failed"));
            }
            return get(reply, "value");
        }

        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /** Separate reusable terrain readers keep chunk bursts off the command connection lifecycle. */
    public static final class TerrainReader implements AutoCloseable {
        private final Lease lease;
        private final ArrayDeque<RpcConnection> idle = new ArrayDeque<>(3);
        private final Set<RpcConnection> readers = new HashSet<>();
        private boolean closed;

        public TerrainReader(Lease lease) { this.lease = lease; }

        public static boolean supports(String operation) { return TERRAIN_READS.contains(operation); }

        public JsonElement call(String operation, JsonObject arguments, String id) throws IOException {
            if (!supports(operation)) throw new IllegalArgumentException("Only terrain reads can be retried");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (long pause = 50;; pause = Math.min(pause * 2, 500)) {
                try { return read(operation, arguments, id, deadline); }
                catch (EOFException | SocketException | SocketTimeoutException failed) {
                    // Reads can retry an expired idle socket or brief contention at the listener.
                    if (deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(pause)) throw failed;
                    try { Thread.sleep(pause); }
                    catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Terrain read interrupted", stopped);
                    }
                }
            }
        }

        private RpcConnection acquire() throws IOException {
            synchronized (this) {
                if (closed) throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Terrain reader is closed");
                var pooled = idle.poll();
                if (pooled != null) return pooled;
            }
            var reader = new RpcConnection(lease, TERRAIN_RPC);
            synchronized (this) {
                if (closed) {
                    reader.close();
                    throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Terrain reader is closed");
                }
                readers.add(reader);
            }
            return reader;
        }

        private JsonElement read(String operation, JsonObject arguments, String id, long deadline) throws IOException {
            var reader = acquire();
            boolean reusable = false;
            try {
                var result = reader.call(operation, arguments, id, deadline);
                reusable = true;
                return result;
            } finally {
                synchronized (this) {
                    if (reusable && !closed && idle.size() < 3) idle.add(reader);
                    else {
                        readers.remove(reader);
                        reader.close();
                    }
                }
            }
        }

        @Override public synchronized void close() {
            closed = true;
            readers.forEach(RpcConnection::close);
            readers.clear();
            idle.clear();
        }
    }

    public static ZoneBoxLink openBox(Lease lease) throws IOException {
        return openBinary(lease, BOX);
    }

    public static ZoneBoxLink openEnvironment(Lease lease) throws IOException {
        return openBinary(lease, ENVIRONMENT);
    }

    /** Physical separation reserves both reader and writer capacity even with a full page queue. */
    public static ZoneBoxLink openVisuals(Lease lease) throws IOException { return openBinary(lease,VISUALS); }

    public static ZoneBoxLink openCapabilities(Lease lease) throws IOException {
        return openBinary(lease,CAPABILITIES);
    }

    public static ZoneBoxLink openMount(Lease lease) throws IOException { return openBinary(lease,MOUNT); }

    private static boolean binaryGrant(Lease lease, int type) {
        if (type==MOUNT) return lease.settings.has("scope") && lease.settings.has("boxNative")
            && number(lease.settings,"boxWire",0)==ZoneBoxLink.VERSION;
        if (type==CAPABILITIES && !lease.settings.has("scope")) return false;
        if (type == ENVIRONMENT || type == VISUALS) return lease.settings.has("scope")
            && (lease.settings.has("columnNative") || lease.settings.has("boxNative"));
        return (lease.settings.has("boxNative") || lease.settings.has("columnNative") && lease.settings.has("resourceHost"))
            && number(lease.settings, "boxWire", 0) == ZoneBoxLink.VERSION;
    }

    private static ZoneBoxLink openBinary(Lease lease, int type) throws IOException {
        if (!binaryGrant(lease, type)) throw new IOException("Missing native projection grant");
        Socket socket = connect();
        try {
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            RelayAuth.client(socket, in, out, type, lease.token, lease.peer);
            var hello = object("instance", lease.instance, "session", lease.session, "boxWire", ZoneBoxLink.VERSION);
            if (type == CAPABILITIES) hello.addProperty("methods", CapabilityMemory.preference());
            write(out, hello, HANDSHAKE_BYTES - 6);
            out.flush();
            var link = new ZoneBoxLink(socket, in, out, string(lease.settings, "scope"),
                type==CAPABILITIES ? !hostArbitrates(lease) : null,type==MOUNT);
            try {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
                if (type == CAPABILITIES) link.memory = CapabilityMemory.join(socket, in, out, lease.peer, deadline);
                if (readBytes(socket, in, 1, deadline)[0] != PROTOCOL)
                    throw new IOException("Box relay rejected the authenticated session");
                socket.setSoTimeout(0);
                link.start();
                return link;
            } catch (IOException | RuntimeException | Error failure) {
                link.close();
                throw failure;
            }
        } catch (IOException | RuntimeException failed) {
            socket.close();
            throw failed;
        }
    }

    // Both ends read the same authenticated grant. Only the lane's two complementary
    // roles and serial parity depend on the election, never world or player authority.
    private static boolean hostArbitrates(Lease lease) {
        return !lease.settings.has("hostArbitrates") || lease.settings.get("hostArbitrates").getAsBoolean();
    }

    public static HandoffPeer openHandoff(Lease lease) throws IOException {
        Socket socket = connect();
        try {
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            RelayAuth.client(socket, in, out, HANDOFF, lease.token, lease.peer);
            write(out, object("instance", lease.instance, "session", lease.session,
                "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF), HANDSHAKE_BYTES - 6);
            out.flush();
            if (in.readUnsignedByte() != PROTOCOL)
                throw new IOException("Handoff control rejected the authenticated session");
            socket.setSoTimeout(0);
            return new HandoffPeer(lease.peer.process, new ZoneHandoffControl.Link(socket, in, out,null));
        } catch (IOException | RuntimeException failed) {
            socket.close();
            throw failed;
        }
    }

    /** Each endpoint sends its latest state independently of the other endpoint's render cadence. */
    public static final class FrameControl implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream in;
        private final DataOutputStream out;
        private final Semaphore changed = new Semaphore(0);
        private final AtomicBoolean dirty = new AtomicBoolean();

        private final Lease lease;
        private final String threadName;
        private final LoopbackHub hub;
        private volatile boolean closed;
        public Lease lease() { return lease; }

        private FrameControl(Socket socket, DataInputStream in, DataOutputStream out, Lease lease, String threadName, LoopbackHub hub) {
            this.hub = hub;
            this.lease = lease;
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.threadName = threadName;
        }

        public boolean open() { return !closed && (hub==null || hub.approved==lease); }

        public void signal() {
            if (dirty.compareAndSet(false, true)) changed.release();
        }

        /** Runs the reader until disconnect. Only the independent writer evaluates the snapshot. */
        public void read(Supplier<JsonObject> snapshot, Consumer<JsonObject> receiver) throws IOException {
            var writer = daemon(() -> send(snapshot), threadName);
            signal();
            writer.start();
            try {
                while (open()) {
                    receiver.accept(FrameControlPacket.read(in));
                }
            } finally {
                close();
                writer.interrupt();
            }
        }

        private void send(Supplier<JsonObject> snapshot) {
            try {
                JsonObject previous = null;
                while (open()) {
                    changed.acquire();
                    dirty.set(false);
                    var latest = snapshot.get();
                    if (latest.equals(previous)) continue;
                    FrameControlPacket.write(out, latest);
                    previous = latest;
                }
            } catch (IOException | InterruptedException | RuntimeException failed) {
                close();
            }
        }

        @Override public void close() {
            closed=true;
            try { socket.close(); } catch (IOException ignored) {}
            signal();
        }
    }

    public static FrameControl openFrameControl(Lease lease) throws IOException {
        return openControl(lease, FRAME_CONTROL, "Epoch Nexus frame control writer", "Frame control rejected the authenticated session");
    }

    public static FrameControl openSessionControl(Lease lease) throws IOException {
        return openControl(lease, SESSION_CONTROL, "Epoch Nexus session control writer", "Session control rejected the authenticated session");
    }

    private static FrameControl openControl(Lease lease, int type, String threadName, String rejected) throws IOException {
        Socket socket = connect();
        try {
            var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            RelayAuth.client(socket, in, out, type, lease.token, lease.peer);
            write(out, object("instance", lease.instance, "session", lease.session), HANDSHAKE_BYTES - 6);
            if (in.readUnsignedByte() != PROTOCOL)
                throw new IOException(rejected);
            socket.setSoTimeout(0);
            return new FrameControl(socket, in, out, lease, threadName, null);
        } catch (IOException | RuntimeException failed) {
            socket.close();
            throw failed;
        }
    }

    private static Socket connect() throws IOException {
        return connect(250);
    }

    private static Socket connect(int timeout) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(address(port()), timeout);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(1500);
            return socket;
        } catch (IOException failed) {
            socket.close();
            throw failed;
        }
    }

    private static byte[] parseKey(String key) throws IOException {
        if (key.length() != 64) throw new IOException("Invalid local token length");
        try { return HexFormat.of().parseHex(key); }
        catch (IllegalArgumentException malformed) { throw new IOException("Invalid local token", malformed); }
    }

    private static JsonElement read(Socket socket, DataInputStream input, int limit, long deadline) throws IOException {
        int size = ByteBufferReader.length(readBytes(socket, input, 4, deadline));
        if (size <= 0 || size > limit) throw new IOException("Local frame exceeds byte budget");
        return JsonParser.parseString(new String(readBytes(socket, input, size, deadline), StandardCharsets.UTF_8));
    }

    static byte[] readBytes(Socket socket, DataInputStream input, int size, long deadline) throws IOException {
        byte[] bytes = new byte[size];
        for (int offset = 0; offset < size;) {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new SocketTimeoutException("Local frame deadline elapsed");
            socket.setSoTimeout(Math.max(1, (int) TimeUnit.NANOSECONDS.toMillis(left)));
            int count = input.read(bytes, offset, size - offset);
            if (count < 0) throw new EOFException();
            offset += count;
        }
        return bytes;
    }

    private static final class ByteBufferReader {
        static int length(byte[] bytes) { return java.nio.ByteBuffer.wrap(bytes).getInt(); }
    }

    private static void write(DataOutputStream output, JsonElement frame, int limit) throws IOException {
        byte[] bytes = encode(frame);
        if (bytes.length > limit) throw new IOException("Local frame exceeds byte budget");
        output.writeInt(bytes.length);
        output.write(bytes);
        output.flush();
    }

    private static Thread daemon(Runnable task, String name) {
        var thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        synchronized (this) { if (pending != null) pending.result.complete(false); }
        revoke();
        auth.close();
        synchronized (connections) {
            try { server.close(); } catch (IOException ignored) {}
            for (Socket socket : connections) try { socket.close(); } catch (IOException ignored) {}
            workers.shutdownNow();
        }
    }
}
