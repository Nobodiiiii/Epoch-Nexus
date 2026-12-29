package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import com.google.gson.GsonBuilder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Session-scoped socket commands and status, with an atomic file mirror for local tools. */
public final class BridgeFiles {
    public static final class Command {
        public String id, action, path, sessionId, worldId, transactionId, checkpoint, token, dimension;
        public String zoneScope;
        public String zoneCrossing;
        public String zoneSwitchFailure;
        public String zoneBorderMode, zoneBorderPhase;
        public JsonObject zoneLanding;
        public JsonObject zonePart;
        public JsonArray zoneColumns;
        public long zonePlayerEpoch;
        public long zoneFinalInput;
        public long scopeEpoch, zoneRevision, zoneSimulationTick;
        public boolean zoneActivation;
        public boolean zoneRetainColumns;
        public boolean zoneFindSafe;
        public int x,y,z;
    }
    public volatile long windowHandle;
    public volatile boolean clientReady;
    public final Map<String, Object> diagnostics = new ConcurrentHashMap<String, Object>();
    private final Path directory;
    private final String version;
    private String lastCommand = "";
    private String lastId = "", lastPhase = "STARTING", lastDetail = "";
    private long lastRequest, lastMirror;
    private final Object statusOutput = new Object();
    private volatile long statusRevision;
    private volatile boolean heartbeatPending;
    private boolean frameUpdatePending;
    public synchronized void presented(boolean ready) {
        boolean changed = clientReady != ready;
        clientReady = ready;
        if (changed && WorldAccess.zoneOpening()) {
            if (heartbeatPending) frameUpdatePending = true;
            else heartbeat();
        }
    }

    // One bounded-in-flight heartbeat per adapter. No dedicated thread survives an idle client.
    private static final ThreadPoolExecutor HEARTBEATS = new ThreadPoolExecutor(0, 1, 2, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(), task -> {
                Thread worker = new Thread(task, "Epoch Nexus status heartbeat");
                worker.setDaemon(true);
                return worker;
            });
    private static final String PID = java.lang.management.ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
    private String transactionId = "";
    private final Map<String,String[]> replies = new LinkedHashMap<String,String[]>(64, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String,String[]> entry) { return size() > 64; }
    };
    private final Map<String,JsonObject> zoneResponses = new LinkedHashMap<String,JsonObject>(4, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,JsonObject> entry) { return size() > 4; }
    };
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private String listening="";
    private volatile Command incoming;
    private Thread reader;

    private JsonObject address(String session) {
        JsonObject args=new JsonObject();args.addProperty("session",session);
        args.addProperty("instance",System.getProperty("nexus.instanceId",""));
        return args;
    }
    private WorldService service() {
        String directory=System.getProperty("nexus.ipcAuthority","");
        return directory.isEmpty()?null:WorldService.open(Paths.get(directory),System.getProperty("nexus.worldId",""));
    }
    private void listen(WorldService service,String session) {
        if (session.isEmpty() || service==null || session.equals(listening)) return;
        if (reader!=null) reader.interrupt();
        listening=session; incoming=null;
        JsonObject args=address(session);
        reader=new Thread(() -> {
            long after=0;
            Thread self=Thread.currentThread();
            while (!self.isInterrupted()) try {
                args.addProperty("after",after);
                JsonObject event=service.call("nextCommand",args).getAsJsonObject();
                long sequence=event.get("seq").getAsLong();
                if (sequence!=after) {
                    synchronized (BridgeFiles.this) {
                        if (reader!=self) return;
                        incoming=GSON.fromJson(event.get("command"),Command.class);
                        BridgeFiles.this.notifyAll();
                    }
                    after=sequence;
                }
            } catch (Exception failure) {
                if (self.isInterrupted()) return;
                diagnostics.put("transportError",failure.toString());
                try { Thread.sleep(250); } catch (InterruptedException stop) { return; }
            }
        },"Epoch Nexus control connection");
        reader.setDaemon(true); reader.start();
    }

    public BridgeFiles(Path directory, String version) {
        this.directory = directory.toAbsolutePath(); this.version = version;
        try {
            Files.createDirectories(this.directory);
            status("", "STARTING", "Starting Epoch Nexus " + version);
        }
        catch (Exception e) { throw new IllegalStateException("Cannot initialize Epoch Nexus control directory", e); }
    }

    public synchronized void beginRelay() {
        resetChannel();
        diagnostics.remove("transportError");
        diagnostics.remove("zoneProjectionError");
        diagnostics.remove("zoneCloseError");
        status("", "STANDBY", "Epoch Nexus relay attached");
    }

    public synchronized void endRelay() {
        resetChannel();
        status("", "NO_WORLD", "Epoch Nexus relay detached");
    }

    private void resetChannel() {
        if (reader != null) reader.interrupt();
        reader = null;
        listening = "";
        incoming = null;
        replies.clear();
        zoneResponses.clear();
        lastCommand = "";
        transactionId = "";
        clientReady = false;
        diagnostics.remove("zoneServerTickAt");
    }

    private Command take(Command command) {
        if (command!=null) {
            if (incoming==command) incoming=null;
            lastCommand=command.id;
            transactionId=command.transactionId==null?"":command.transactionId;
            System.setProperty("nexus.transactionId",transactionId);
        }
        return command;
    }
    public synchronized Command poll() {
        Command c=pendingCommand();
        if(c!=null && (lifecycle(c.action) || "endsession".equals(c.action))) return null;
        return take(c);
    }

    /** Keep pumping native packets while frozen, but wake immediately for the next server command. */
    public synchronized void awaitFrozenCommand() throws InterruptedException {
        if (incoming==null || lifecycle(incoming.action) || "endsession".equals(incoming.action)) wait(10);
    }
    public synchronized Command pollLifecycle(boolean outsideWorld) {
        Command c=pendingCommand();
        if(c!=null && (lifecycle(c.action) || "endsession".equals(c.action) || outsideWorld && "shutdown".equals(c.action)))
            return take(c);
        return null;
    }
    // The render thread may be inside loadLevel. Leave the actual park and its acknowledgement to it.
    boolean parkPending(String scope) {
        Command command = incoming;
        return command != null && "zonepark".equals(command.action) && scope.equals(command.zoneScope)
            && matchesSession(command);
    }
    synchronized boolean managedWorldEnded() {
        return AutoRuntime.managed() && "NO_WORLD".equals(lastPhase);
    }
    private static boolean lifecycle(String action) {
        return "zonepark".equals(action) || "zoneopen".equals(action);
    }

    public synchronized boolean needsWorldTick() {
        Command command = pendingCommand();
        return command != null && (command.action.startsWith("zone") || "shutdown".equals(command.action));
    }

    private static boolean matchesSession(Command command) {
        String session = AutoRuntime.activeSessionId(), world = System.getProperty("nexus.worldId", "");
        return !session.isEmpty() && !world.isEmpty() && session.equals(command.sessionId) && world.equals(command.worldId);
    }

    private Command pendingCommand() {
        boolean noWorld = "NO_WORLD".equals(lastPhase);
        boolean managedEnded = noWorld && AutoRuntime.managed();
        if (noWorld && !managedEnded && !WorldAccess.idle() && !WorldAccess.closing()) return null;
        try {
            String active=System.getProperty("nexus.sessionId","");
            listen(service(),active);
            Command command=incoming;
            if (command != null && (!matchesSession(command) || lastCommand.equals(command.id)
                    || managedEnded && !"shutdown".equals(command.action))) {
                incoming=null;
                command=null;
            }
            if (command == null || command.id == null || command.action == null) return null;
            if (managedEnded && !"shutdown".equals(command.action)) return null;
            if (!matchesSession(command)) return null;
            String[] completed = replies.get(command.id);
            if (completed != null) {
                if (incoming==command) incoming=null;
                if (!command.id.equals(lastId)) {
                    transactionId = command.transactionId == null ? "" : command.transactionId;
                    status(command.id, completed[0], completed[1], zoneResponses.get(command.id));
                }
                return null;
            }
            if (command.id.equals(lastCommand)) return null;
            if (!(command.action.startsWith("zone") || Set.of("shutdown", "reloadrules", "catalog", "leaveworld").contains(command.action)))
                return null;
            return command;
        } catch (Exception e) { diagnostics.put("transportError", e.toString()); return null; }
    }

    public synchronized void status(String commandId, String phase, String detail) {
        status(commandId, phase, detail, null);
    }

    public synchronized void status(String commandId, String phase, String detail, JsonObject zoneResponse) {
        boolean transition=!Objects.equals(lastId,commandId) || !Objects.equals(lastPhase,phase);
        lastId = commandId == null ? "" : commandId;
        lastPhase = phase;
        lastDetail = detail;
        if (!lastId.isEmpty()) {
            replies.put(lastId, new String[]{phase, detail});
            if (zoneResponse != null) zoneResponses.put(lastId, zoneResponse);
        }
        statusRevision++;
        // An already sending heartbeat must finish before the command acknowledgement is published.
        synchronized (statusOutput) {
            publishStatus(statusSnapshot(), service(), transition);
        }
    }

    private Map<String,Object> statusSnapshot() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("instanceId",System.getProperty("nexus.instanceId",""));
        data.put("managed",AutoRuntime.managed());
        data.put("pid",PID);
        data.put("mounted",!WorldAccess.idle() && !"false".equals(System.getProperty("nexus.saveMounted")));
        data.put("version", version); data.put("commandId", lastId); data.put("phase", lastPhase); data.put("detail", lastDetail);
        if (AutoRuntime.managed()) {
            data.put("zoneLifecycle", WorldAccess.peerLifecycle());
            if (WorldAccess.localExit()) data.put("zoneLocalExit", true);
            String failure = WorldAccess.failureDetail();
            if (!failure.isEmpty()) data.put("zoneFailure", failure);
        }
        data.put("sessionId", System.getProperty("nexus.sessionId", "")); data.put("worldId", System.getProperty("nexus.worldId", ""));
        data.put("transactionId", transactionId);
        data.put("windowHandle", windowHandle); data.put("clientReady", clientReady);
        data.put("updatedAt", System.currentTimeMillis()); data.put("diagnostics", RuntimeDiagnostics.snapshot(diagnostics));
        JsonObject response = zoneResponses.get(lastId);
        if (response != null) data.put("zoneResponse", response);
        return data;
    }

    private void publishStatus(Map<String,Object> data, WorldService bus, boolean transition) {
        String session=(String)data.get("sessionId");
        if (bus!=null && !session.isEmpty()) try {
            JsonObject args=new JsonObject();
            args.addProperty("session",session);
            args.addProperty("instance",(String)data.get("instanceId"));
            args.add("status",GSON.toJsonTree(data)); bus.call("postStatus",args);
        } catch (IOException failure) { diagnostics.put("transportError",failure.toString()); }
        data.remove("zoneResponse");
        long now=System.currentTimeMillis();
        if(transition || lastMirror==0 || now-lastMirror>=2000) {
            RuntimeDiagnostics.append(data);
            write(directory.resolve("status.json"),data); lastMirror=now;
        }
    }

    public synchronized void heartbeat() {
        if (heartbeatPending) return;
        heartbeatPending=true;
        final long revision=statusRevision;
        final var route = AutoRuntime.remote();
        final String session=System.getProperty("nexus.sessionId","");
        final String world=System.getProperty("nexus.worldId","");
        final String authority=System.getProperty("nexus.ipcAuthority","");
        HEARTBEATS.execute(() -> {
            try {
                Map<String,Object> data;
                synchronized (BridgeFiles.this) {
                    if (revision!=statusRevision) return;
                    data=statusSnapshot();
                }
                // Never hold the command-polling monitor across heartbeat socket/file I/O.
                synchronized (statusOutput) {
                    if (revision!=statusRevision || route != AutoRuntime.remote() || !session.equals(data.get("sessionId")) || !world.equals(data.get("worldId"))
                            || !session.equals(System.getProperty("nexus.sessionId",""))
                            || !world.equals(System.getProperty("nexus.worldId",""))
                            || !authority.equals(System.getProperty("nexus.ipcAuthority",""))) return;
                    WorldService bus=authority.isEmpty()?null:WorldService.open(Paths.get(authority),world);
                    publishStatus(data,bus,false);
                }
            } catch (RuntimeException failure) {
                diagnostics.put("transportError",failure.toString());
            } finally {
                synchronized(BridgeFiles.this){
                    heartbeatPending=false;
                    if(frameUpdatePending){frameUpdatePending=false;heartbeat();}
                }
            }
        });
    }
    public synchronized void worldStopped() {
        statusRevision++;
        if (AutoRuntime.managed() && WorldAccess.zoneProjection() != null) { clientReady=false; return; }
        resetChannel();
        diagnostics.clear();
        status("", "NO_WORLD", "World session closed");
    }


    private static void write(Path path, Object data) {
        Path temp = null;
        try {
            temp = Files.createTempFile(path.getParent(), "bridge-", ".tmp");
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) { GSON.toJson(data, writer); }
            boolean moved = false;
            for (int attempt = 0; !moved; attempt++) {
                try {
                    try { Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException ignored) { Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING); }
                    moved = true;
                } catch (AccessDeniedException sharingViolation) {
                    if (attempt >= 40) throw sharingViolation;
                    try { Thread.sleep(5); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                }
            }
        } catch (IOException e) { throw new IllegalStateException("Epoch Nexus IPC write failed: " + path, e); }
        finally { if (temp != null) try { Files.deleteIfExists(temp); } catch(IOException ignored) {} }
    }
}
