package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.protocol.TransportHello;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.jar.JarFile;

/** Per-process observations. The status mirror and optional debug chat sample these counters. */
public final class RuntimeDiagnostics {
    private RuntimeDiagnostics() {}

    public enum Hook {
        BLOCK_TICK, MUTATION, TILE_LOOKUP, TILE_TICK, CONTAINER, ENTITY_TICK, RENDER, LIGHT_TRACKING, FEEDBACK,
        BLOCK_PACKET, CLIENT_STORAGE, ITEM_PREDICTION, PICK_ITEM;

        private volatile String binding = "unchecked";
        private volatile boolean executed;
        public boolean bound(boolean present) {
            binding = present ? "bound" : "missing";
            return present;
        }
        public void disabled() { binding = "disabled"; }
        public void entered() {
            if (!executed) {
                if (binding.equals("unchecked")) binding = "observed";
                executed = true;
            }
        }
    }

    public enum Count {
        WORLD_PAGE_MISS, WORLD_STALE, WORLD_UNBOUND, WORLD_WRITE_DENIED, WORLD_BOUNDARY_LIGHT_QUERIES,
        WORLD_HELD_COLLISION, WORLD_HELD_CLEAR, WORLD_HELD_PENDING, WORLD_MOVEMENT_PENDING, WORLD_POSITION_PACKET,
        BLOCK_READ, BLOCK_EXECUTED, BLOCK_RECEIPT, BLOCK_ACQUIRED, BLOCK_REFUSED,
        BLOCK_NEIGHBOR_QUEUED, BLOCK_NEIGHBOR_CHANGED, BLOCK_NEIGHBOR_SHAPE, BLOCK_NEIGHBOR_OUTPUT, BLOCK_NEIGHBOR_STALE,
        BLOCK_NEIGHBOR_DEFERRED, BLOCK_NEIGHBOR_FAILED, BLOCK_NEIGHBOR_PROJECTED,
        BLOCK_READ_OPEN, BLOCK_READ_REUSE, BLOCK_HARDNESS_OPEN, BLOCK_HARDNESS_REUSE,
        BLOCK_READ_CONTENTION, BLOCK_READ_PRIORITY_WAIT, BLOCK_HARDNESS_REFUSED, BLOCK_HARDNESS_UNBREAKABLE,
        BLOCK_LOCAL_DENIED, BLOCK_NO_REPLY, BLOCK_OWNER_DENIED, BLOCK_PROBE_DENIED,
        BLOCK_SCOPE_DENIED, BLOCK_SESSION_DENIED, BLOCK_RECEIPTS_BUSY, BLOCK_ENTRY_DENIED,
        BLOCK_SESSION_OFFLINE, BLOCK_SESSION_LAYOUT, BLOCK_SESSION_SAVING, BLOCK_SESSION_PAUSED, BLOCK_SESSION_CLOSING,
        BLOCK_HARDNESS_SESSION, BLOCK_HARDNESS_NO_REPLY, BLOCK_HARDNESS_NO_VALUE, BLOCK_HARDNESS_VALUE,
        BLOCK_HARDNESS_BYPASS, BLOCK_HARDNESS_UNREADABLE, BLOCK_HARDNESS_HEIGHT, BLOCK_HARDNESS_BACKOFF,
        BLOCK_HARDNESS_LOCAL,
        BLOCK_HARDNESS_PEER_REFUSED, BLOCK_HARDNESS_TIMEOUT,
        BLOCK_ADMISSION_REFUSED, BLOCK_ADMISSION_TIMEOUT, BLOCK_UNSENT, BLOCK_REPLY_LOST,
        BLOCK_PICK_BUSY, BLOCK_PICK_STALE, BLOCK_PICK_REJECTED, BLOCK_PICK_MISS, BLOCK_PICK_CHANGED, BLOCK_PICK_ENTITY_FIRST,
        BLOCK_PICK_ITEM_REQUEST, BLOCK_PICK_ITEM_EXECUTED, BLOCK_PICK_ITEM_EMPTY, BLOCK_PICK_ITEM_STACK,
        BLOCK_PICK_ITEM_REFUSED, BLOCK_PICK_ITEM_TIMEOUT, BLOCK_PICK_ITEM_ERROR, BLOCK_PICK_ITEM_REUSE,
        BLOCK_FRAME_CHANGED, BLOCK_FRAME_STALE, BLOCK_FRAME_TARGET, BLOCK_INPUT_BUSY, BLOCK_INPUT_INVALID,
        BLOCK_USE_REFUSED, BLOCK_INPUT_ERROR, BLOCK_LOAN_SAVING, BLOCK_LOAN_EXPIRED, BLOCK_LOAN_TIMEOUT,
        BLOCK_UNLOADED, BLOCK_NOT_OWNER,
        BLOCK_USE_CLIENT, BLOCK_USE_SERVER, BLOCK_USE_REPEAT, BLOCK_USE_TURN, BLOCK_USE_TURN_PASSED,
        BLOCK_USE_SCROLL, BLOCK_USE_SCREEN, BLOCK_USE_RELEASE, BLOCK_USE_PACKET, BLOCK_USE_EXPIRED,
        BLOCK_USE_HUD_ONLY, BLOCK_USE_HUD_SENT, BLOCK_USE_HUD_SKIPPED,
        BLOCK_FEEDBACK_ADMITTED, BLOCK_MENU_INPUT, BLOCK_MENU_REJECTED, BLOCK_MENU_TIMEOUT, BLOCK_USE_DENIED,
        BLOCK_ITEM_RESUMED, BLOCK_ITEM_REJECTED, BLOCK_ITEM_RESERVED, BLOCK_ITEM_RELEASED,
        WORLD_LAYOUT_CHANGED, WORLD_UNAVAILABLE, WORLD_NOT_ELIGIBLE, WORLD_OCCUPIED, WORLD_NOT_AUTHORIZED,
        WORLD_SUPPORT_CHANGED, WORLD_PLACEMENT_REJECTED, WORLD_STRUCTURE_DENIED,
        WORLD_RESERVATION_BUSY, WORLD_RESERVATION_EXPIRED, WORLD_RESERVATION_UNSENT,
        WORLD_RESERVATION_REFUSED, WORLD_RESERVATION_INTERRUPTED, WORLD_RESERVATION_NO_REPLY,
        WORLD_PROXY_DENIED, WORLD_EXCHANGE_DENIED, WORLD_GUARD_DENIED, WORLD_SAVE_WAIT,
        PORT_REQUEST, PORT_DISPATCH, PORT_WRITE, PORT_OFFLINE, PORT_NOT_OWNER, PORT_MISSING,
        PORT_EXPOSED, PORT_ABSENT, PORT_WAIT_WINDOW, PORT_INVALIDATED,
        PORT_REVOKED, PORT_UNLOADED, PORT_REBOUND, PORT_RETIRED, PORT_RESUMED, PORT_SUPERSEDED,
        PORT_PROVIDER_CHANGED, PORT_UNREPRESENTABLE, PORT_REFUSED, PORT_ERROR, PORT_RECEIPT, PORT_STACK_LIMIT, PORT_NO_WINDOW,
        ACTOR_CANDIDATE, ACTOR_REQUEST, ACTOR_INVOKED, ACTOR_REJECTED, ACTOR_STALE, ACTOR_NOT_OWNER,
        ACTOR_FILTERED, ACTOR_UNAVAILABLE, ACTOR_INTERACTION_DENIED, ACTOR_RECEIPT, ACTOR_USE_CONSUMED, ACTOR_USE_UNCONSUMED,
        ACTOR_SESSION_DENIED, ACTOR_RECEIPTS_BUSY, ACTOR_CHILD_DENIED, ACTOR_ENTRY_DENIED, ACTOR_ADMISSION_REFUSED,
        ACTOR_CHILD_RECEIPT, ACTOR_CHILD_FALSE, ACTOR_CHILD_REJECTED,
        ACTOR_PLAYER_CAPABILITY, ACTOR_PLAYER_CAPABILITY_MISS, ACTOR_OBSERVER_REMOVAL_BATCH,
        ACTOR_EFFECT_READ, ACTOR_EFFECT_UNAVAILABLE, ACTOR_EFFECT_TICK, ACTOR_EFFECT_STEP_MISSED,
        ACTOR_EFFECT_CURE, ACTOR_EFFECT_HURT, ACTOR_EFFECT_END, ACTOR_EFFECT_STALE,
        SPACE_RESOLVED, SPACE_MISMATCH, SPACE_PROXY_UPDATE, SPACE_SHAPE_CHANGE,
        SPACE_CLIENT_CHUNK, SPACE_CLIENT_TILE, SPACE_CLIENT_ANIMATE, SPACE_CLIENT_PARTICLE,
        SPACE_MOVE_PREPARED, SPACE_MOVE_APPLIED, SPACE_MOVE_REFUSED, SPACE_GRID_COLLISION,
        SPACE_PHYSICS_CHECK, SPACE_PHYSICS_WAIT, SPACE_POSE_REBASED, SPACE_COLLIDER_BUILD, SPACE_COLLIDER_CHANGE,
        SPACE_COLLIDER_RESTORE, SPACE_COLLIDER_BAKED, SPACE_BOUNDS_SAMPLED, SPACE_BOUNDS_REJECTED,
        SPACE_LAYER_CAPTURE, SPACE_MODEL_DRAW, SPACE_MODEL_PENDING, SPACE_MOTION_QUERY, SPACE_MOTION_SOLVED, SPACE_MOTION_CONTACT,
        SPACE_MOTION_REFUSED, SPACE_MOTION_FAILED, SPACE_MOTION_TIMEOUT, SPACE_MOTION_DEFERRED,
        SPACE_MOTION_EMPTY, SPACE_RAY_EMPTY, SPACE_RAY_TIMEOUT, SPACE_RAY_REPLACED,
        SPACE_QUERY_QUEUE_FULL, SPACE_QUERY_EXPIRED, SPACE_REPLY_DROPPED, SPACE_REQUEST_DROPPED,
        SPACE_LAYOUT_STALE, SPACE_DIRECTORY_STALE, SPACE_IDENTITY_STALE, SPACE_PLAYER_STALE, SPACE_BODY_INELIGIBLE,
        SPACE_DIRECTORY_LOCAL_LAYOUT, SPACE_DIRECTORY_PEER_LAYOUT, SPACE_DIRECTORY_NO_BASE, SPACE_DIRECTORY_EXPIRED,
        SPACE_MOTION_DURING_READ,
        SPACE_MOTION_PLAYER_QUERY, SPACE_MOTION_PLAYER_REFUSED, SPACE_MOTION_MOVEMENT_ONLY,
        SPACE_MOTION_CLIENT_ENTITY, SPACE_MOTION_CLIENT_CONTACT, SPACE_MOTION_SUPPORT_TICK,
        SPACE_RAY_QUERY, SPACE_RAY_HIT, SPACE_RAY_REFUSED, SPACE_POINT_REFUSED,
        SPACE_DROP_TRANSFORMED, SPACE_DROP_DEFERRED,
        SPACE_WORLD_RAY_QUERY, SPACE_WORLD_RAY_SELECTED, SPACE_RAY_EVICTED,
        SPACE_RAY_WAIT_LAYOUT, SPACE_RAY_SUPERSEDED, SPACE_RAY_EXPIRED,
        SPACE_MOUSE_HIT, SPACE_MOUSE_CLICK, SPACE_OUTLINE_DRAW, SPACE_OUTLINE_FAILED;

        private final LongAdder total = Features.DETAILS ? new LongAdder() : null;
        public void hit() { if (Features.DETAILS) total.increment(); }
        public void add(long n) { if (Features.DETAILS && n != 0) total.add(n); }
        public long total() { return Features.DETAILS ? total.sum() : 0; }

        // One packed position per reason. No game objects or formatted strings on the caller's thread.
        private long cell;
        private String method;
        private String reason;
        private int interfaces;
        // Only fixed branch names are keys. Request IDs, positions and revisions
        // belong to the last sample, never to an unbounded set of counters.
        private Map<String,Long> causes;
        private void cause(String key) {
            if (causes==null) causes=new LinkedHashMap<>();
            causes.merge(key,1L,Long::sum);
        }
        public synchronized void rejected(long position,Enum<?> operation,String key) {
            if (!Features.DETAILS) return;
            cause(key);
            hit(position,operation,0,key);
        }
        public synchronized void event(String key,String sample) {
            if (!Features.DETAILS) return;
            cause(key);
            reason=sample;
            hit();
        }
        private synchronized Map<String,Long> causes() {
            return causes==null ? null : new LinkedHashMap<>(causes);
        }
        public void hit(long position, Enum<?> operation) {
            hit(position,operation,0,null);
        }
        public synchronized void hit(long position, Enum<?> operation, int mask, String detail) {
            if (!Features.DETAILS) return;
            cell = position;
            method = operation == null ? "" : operation.name();
            reason = detail;
            interfaces = mask;
            hit();
        }
        private synchronized String detail() {
            String value = example();
            if (value.isEmpty()) return reason==null ? "" : reason;
            for (int bits=interfaces;bits!=0;bits&=bits-1) {
                int bit=Integer.numberOfTrailingZeros(bits);
                value += " " + switch (bit%3) { case 0 -> "ITEM"; case 1 -> "FLUID"; default -> "ENERGY"; }
                    + "/" + switch (bit/3) {
                        case 0 -> "UNSIDED"; case 1 -> "DOWN"; case 2 -> "UP"; case 3 -> "NORTH";
                        case 4 -> "SOUTH"; case 5 -> "WEST"; default -> "EAST";
                    };
            }
            return reason==null ? value : value+" "+reason;
        }
        public synchronized String example() {
            return method == null ? "" : (method.isEmpty() ? "" : method + " ")
                + "(" + ZoneCells.x(cell) + ", " + ZoneCells.y(cell) + ", " + ZoneCells.z(cell) + ")";
        }
    }

    // Missing is the integer sentinel, not the raw bits of the native float -1.
    public static void hardness(long cell,int bits) {
        if (bits==-1) Count.BLOCK_HARDNESS_REFUSED.hit(cell,null);
        else if (bits==Float.floatToRawIntBits(-1.0f)) Count.BLOCK_HARDNESS_UNBREAKABLE.hit();
    }

    private static final long STARTED = System.currentTimeMillis();
    private static volatile Map<String,Object> identity;
    private static volatile Map<String,Object> protocols;
    private static volatile String spatialAdapter = "not_applicable";
    private static volatile UUID lastSpace;

    public static void spatialAdapter(String state) { spatialAdapter = state; }
    public static void space(UUID value) {
        if (Features.DETAILS && value != null) {
            Count.SPACE_RESOLVED.hit();
            if (!value.equals(lastSpace)) lastSpace = value;
        }
    }

    /** Run once, before gameplay. Use the actual loader archive, including a virtual code source. */
    public static void initialize(Class<?> adapter) {
        var info = new LinkedHashMap<String,Object>();
        info.put("java", System.getProperty("java.version"));
        try {
            var path = ProjectionCache.archivePath(adapter);
            info.put("jar", path.getFileName().toString());
            info.put("sha256", HexFormat.of().formatHex(ProjectionCache.digest(path)));
            try (var jar = new JarFile(path.toFile())) {
                var entry = jar.getJarEntry("META-INF/nexus-build.properties");
                if (entry == null) throw new java.io.IOException("Missing build identity");
                var properties = new Properties();
                try (var stream = jar.getInputStream(entry)) { properties.load(stream); }
                for (String key : List.of("game","revision","source"))
                    info.put(key, properties.getProperty(key, "unknown"));
            }
        } catch (Exception | LinkageError unavailable) {
            info.put("identityError", unavailable.getClass().getSimpleName());
        }
        protocols = Map.of("relay",LoopbackHub.PROTOCOL,"box",ZoneBoxLink.VERSION,"frame",TransportHello.FRAME_VERSION,
            "zone",ZoneProtocol.VERSION,"render",ZoneProtocol.FRAME_PIPELINE,"session",ZoneProtocol.SESSION_PIPELINE);
        identity = info;
    }

    private static long number(Map<?,?> source,String key) {
        Object value = source.get(key);
        return value instanceof Number n ? n.longValue() : 0;
    }

    private static Map<String,Object> section(String name,Map<?,?> source,String... keys) {
        var out = new LinkedHashMap<String,Object>();
        if (Features.DETAILS) for (var count : Count.values()) if (count.name().startsWith(name + "_"))
            out.put(count.name().substring(name.length()+1).toLowerCase(Locale.ROOT),count.total.sum());
        for (String key : keys) {
            Object value = source.get(key);
            if (value != null) out.put(key,value);
        }
        return out;
    }

    /** The status envelope also carries command results, inventory summaries and world seals. */
    static Map<String,Object> snapshot(Map<String,Object> diagnostics) {
        if (Features.DETAILS) return new LinkedHashMap<>(diagnostics);
        var summary = new LinkedHashMap<String,Object>();
        diagnostics.forEach((key,value) -> {
            switch (key) {
                case "zonePreparedRevision", "zoneSealedSimulationTick", "zonePreviewTerrainSentRevision",
                     "zoneServerTickAt", "lastSharedSaveErrorAt", "instanceCount", "streamingProtocol" -> summary.put(key,value);
                case "zoneGpuTransport", "environment", "spaceMove", "clientScreen", "zoneCrosshairPeer" -> {}
                default -> {
                    if (!(value instanceof Number)) summary.put(key,value);
                }
            }
        });
        return summary;
    }

    public static void append(Map<String,Object> status) {
        var build = identity;
        if (build == null || !(status.get("diagnostics") instanceof Map<?,?> source)) return;
        var runtime = new LinkedHashMap<String,Object>();
        runtime.put("schema",1);
        runtime.put("since",STARTED);
        runtime.put("build",build);
        runtime.put("protocols",protocols);
        var hooks = new LinkedHashMap<String,Object>();
        for (Hook hook : Hook.values())
            hooks.put(hook.name(),Map.of("binding",hook.binding,"executed",hook.executed));
        runtime.put("hooks",hooks);
        runtime.put("details",Features.DETAILS);
        runtime.put("logLevel",NexusLog.minimum().name());
        runtime.put("featureProfile",Features.PROFILE);
        if (Features.FILE != null) runtime.put("featureFile",Features.FILE.toString());
        runtime.put("errors",section("ERROR",source,"transportError","zoneCoordinatorError","zoneSessionControl",
            "zoneInteractionError","useInputError","pickItemError","serverLoopError","lastSharedSaveError","zoneCloseError","zoneUiFrameError","zoneUiInputError"));
        if (!Features.DETAILS) {
            runtime.put("space",Map.of("adapter",spatialAdapter));
            status.put("runtime",runtime);
            return;
        }
        var render = section("RENDER",source,"zonePairSyncMode","zonePairMode","zonePairReason","zonePairAgeMs","zonePairSwapAgeMs",
            "zonePairWarped","zonePairSwapWarped","zonePairWarpSameView","zonePairWarpSource","zonePairWarpAgeMs","zonePairWarpError",
            "zonePairAccepted","zonePairRepeated","zonePairMisses","zonePairSkipped","zonePairRejectedClicks","zonePairPixels",
            "zonePairGpuBusy","zonePairImmediate","zonePairSwapNew","zonePairSwapRepeated",
            "zoneFragmentLocal","zoneFragmentPeer","zoneFragmentPeerChanges","zoneFragmentSamples","zoneFragmentFallbackSamples",
            "zoneFastSync","zoneGpuTransport","zonePresentedBackend","zoneFrameTransport","zoneRenderMode",
            "zoneGpuUnavailable","zoneCompositeMiss","zonePresentationMiss","zoneSceneError");
        long paired = number(render,"zonePairAccepted");
        long attempts = paired + number(render,"zonePairRepeated") + number(render,"zonePairMisses") + number(render,"zonePairWarped");
        if (attempts > 0) render.put("freshFraction", (double)paired / attempts);
        runtime.put("render",render);
        var world=section("WORLD",source,"terrainView","lastMovementGap","terrainError","zoneProjectionError","zoneBoxSaveError");
        examples(world,"WORLD_");
        runtime.put("world",world);
        var blocks=section("BLOCK",source,"lastBlockRefusal","nativeUseStarted","nativeUseReleased","lastUseRefusal",
            "zoneUseHudCaptured","zoneUseHudPresented");
        if (Count.BLOCK_HARDNESS_REFUSED.total()!=0)
            blocks.put("lastHardnessRefusal",Count.BLOCK_HARDNESS_REFUSED.example());
        runtime.put("blocks",blocks);
        var ports=section("PORT",source,"capabilityLink","capabilityTransport","portPending","portUncertain");
        examples(blocks,"BLOCK_");
        examples(ports,"PORT_");
        runtime.put("ports",ports);
        var entities=section("ACTOR",source,"entityDirectory","actorPending","actorUncertain");
        examples(entities,"ACTOR_");
        runtime.put("entities",entities);
        var spatial = section("SPACE",source,"physicsWaiting","zoneSpaceLayerError","spaceMotionError","spaceMotionDeferred",
            "spaceMove","spaceMoveRefused");
        spatial.put("adapter",spatialAdapter);
        examples(spatial,"SPACE_");
        if (lastSpace != null) spatial.put("lastResolved",lastSpace.toString());
        runtime.put("space",spatial);
        var timing = section("COST",source,"windowTiming");
        timing.put("nexusPhases",TerrainMetrics.diagnostics());
        timing.put("sync",SyncTiming.snapshot());
        runtime.put("timing",timing);
        status.put("runtime",runtime);
    }

    private static void examples(Map<String,Object> section,String prefix) {
        var examples=new LinkedHashMap<String,String>();
        var causes=new LinkedHashMap<String,Map<String,Long>>();
        for (var count:Count.values()) if (count.name().startsWith(prefix)) {
            String name=count.name().substring(prefix.length()).toLowerCase(Locale.ROOT);
            String value=count.detail();
            if (!value.isEmpty()) examples.put(name,value);
            var totals=count.causes();
            if (totals!=null) causes.put(name,totals);
        }
        if (!examples.isEmpty()) section.put("last",examples);
        if (!causes.isEmpty()) section.put("byReason",causes);
    }
}
