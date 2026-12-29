package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.NexusLog;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The panel's selection, scope view and one-shot confirmation. */
public final class ZonePanelState {
    public static final int GRID_SIZE = 9;
    public static final int RADIUS = GRID_SIZE / 2;
    private static final List<String> TERRAIN_MODES = List.of("main", "peer", "player");

    /** The older column command has no geometry until the target is selected. */
    public static boolean creationEnabled(ZoneBounds bounds) {
        if (bounds == null) return Features.ZONE_COLUMN;
        if (bounds.plotId() != null && !Features.SPACE_ZONES) return false;
        if (bounds.isChunkPart()) return Features.ZONE_COLUMN && !bounds.isGeneratedPart();
        if (bounds.isWorkArea()) return bounds.takesMaterials() ? Features.WORK_MATERIALS : Features.WORK_AIR;
        return Features.ZONE_AREA;
    }

    /** The coordinator binds any addition to the active pair. No remote save or instance selection. */
    public static boolean peerAction(ZoneBounds bounds, String name, com.google.gson.JsonObject args) {
        if (args.has("target") || args.has("chunkX") != args.has("chunkZ")) return false;
        if (bounds.isBlockBox() && name.equals("createBox")) {
            try {
                var part = ZoneBounds.readGeometry(args.getAsJsonObject("geometry"));
                if (!part.isBlockBox() || !part.cells().isEmpty() || !part.generated().isEmpty()
                        || part.parts().size() != 1 || part.plotId() != null)
                    return false;
                return !args.has("chunkX") || part.isChunkPart() && part.ownsColumn(
                    args.get("chunkX").getAsBigDecimal().intValueExact(), args.get("chunkZ").getAsBigDecimal().intValueExact());
            } catch (RuntimeException invalid) { return false; }
        }
        if (args.has("chunkX")) {
            if (bounds.isBlockBox() || !"unlock".equals(name)) return false;
            try {
                return bounds.ownsColumn(args.get("chunkX").getAsBigDecimal().intValueExact(),
                    args.get("chunkZ").getAsBigDecimal().intValueExact());
            } catch (RuntimeException invalid) { return false; }
        }
        if (name.equals("mapping")) return bounds.isBlockBox() && args.has("mapping")
            && args.get("mapping").isJsonPrimitive() && args.get("mapping").getAsString().length() <= 256;
        if (name.equals("frameSync")) return args.has("smooth") && args.get("smooth").isJsonPrimitive()
            && args.getAsJsonPrimitive("smooth").isBoolean();
        if (name.equals("logLevel")) return args.has(name) && args.get(name).isJsonPrimitive()
            && args.getAsJsonPrimitive(name).isString() && NexusLog.valid(args.get(name).getAsString());
        if (name.equals("terrainMode")) return bounds.isBlockBox() && args.has(name) && args.get(name).isJsonPrimitive()
            && args.getAsJsonPrimitive(name).isString() && TERRAIN_MODES.contains(args.get(name).getAsString());
        if (name.equals("autoSwitch") || name.equals("debug") || name.equals("waitForZones"))
            return args.has(name) && args.get(name).isJsonPrimitive()
            && args.getAsJsonPrimitive(name).isBoolean();
        if (name.equals("disconnect")) return bounds.isBlockBox();
        return name.equals("unlock") || name.equals("unlockAll") || name.equals("border")
            || bounds.isBlockBox() && (name.equals("unlockBox") || name.equals("releasePart") || name.equals("evacuate"));
    }

    public record Target(String id, String label, String version, String loader, String source,
                         boolean ready, boolean current, String reason) {}

    public record Box(UUID id, ZoneBounds bounds, String phase, long revision) {
        public Box(UUID id, ZoneBounds bounds, String phase) { this(id, bounds, phase, 0); }
        public Box {
            if (id == null || bounds == null || !bounds.isBlockBox()) throw new IllegalArgumentException("无效方块盒");
        }
        public boolean creating() { return "CREATING".equals(phase); }
        public boolean onlyIndependent() { return bounds.terrain().empty() && !bounds.cells().isEmpty(); }
    }

    public record Options(boolean border, boolean smooth, boolean autoSwitch, boolean waitForZones,
                          boolean debug, NexusLog logLevel, String terrainMode, boolean terrainReady) {}

    public static boolean setting(String name) {
        return name.equals("frameSync") || name.equals("autoSwitch") || name.equals("waitForZones")
            || name.equals("debug") || name.equals("logLevel") || name.equals("terrainMode");
    }

    public record View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                       String problem, Options options, boolean hostReady, Box box, ZoneBounds.Kind storage,
                       boolean online, boolean playerOnPeer) {
        public static final View EMPTY = new View(List.of(), Set.of(), "", "offline", "", true, false);
        public View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                    String problem, boolean border, boolean hostReady) {
            this(targets, columns, boundTarget, transport, problem, border, hostReady, null);
        }
        public View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                    String problem, boolean border, boolean hostReady, Box box) {
            this(targets, columns, boundTarget, transport, problem, border, hostReady, box,
                columns.isEmpty() ? ZoneBounds.Kind.BLOCK_BOX : ZoneBounds.Kind.COLUMNS);
        }
        public View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                    String problem, boolean border, boolean hostReady, Box box, ZoneBounds.Kind storage) {
            this(targets, columns, boundTarget, transport, problem,
                new Options(border,false,true,false,false,NexusLog.DEFAULT,"main",false),hostReady,box,storage,false,false);
        }
        public View unavailable() {
            return new View(targets,columns,boundTarget,"error","epoch_nexus.gui.unavailable",options,
                false,box,storage,false,false);
        }
        public View {
            targets = List.copyOf(targets);
            columns = Set.copyOf(columns);
            if (storage == null || box != null && storage != ZoneBounds.Kind.BLOCK_BOX
                || !columns.isEmpty() && storage != ZoneBounds.Kind.COLUMNS)
                throw new IllegalArgumentException("Conflicting zone storage");
        }
    }

    public record Action(String name, ChunkKey chunk, String value, ZoneBounds bounds, UUID request, Box basis) {
        public Action(String name, ChunkKey chunk, String value, ZoneBounds bounds, UUID request) {
            this(name, chunk, value, bounds, request, null);
        }
        public Action(String name, ChunkKey chunk, String value) { this(name, chunk, value, null, null); }
        public static Action createBox(String target, ZoneBounds bounds) { return new Action("createBox", null, target, bounds, UUID.randomUUID()); }
        public static Action column(ChunkKey chunk, String target, String version, UUID request) {
            return new Action("createBox", chunk, target, ZoneBounds.nativeColumn(chunk, version, request), request);
        }

        /** Freeze a coordinate command against the same native part identity as a tuner click. */
        public Action forNativeWorld(UUID zoneId, ZoneBounds current, String version) {
            if (chunk == null || !current.isBlockBox()) return this;
            if (name.equals("create")) return column(chunk, value, version, UUID.randomUUID());
            if (!name.equals("unlock")) return this;
            var generated = current.generatedPart(chunk.x, chunk.z);
            if (generated != null) return new Action("releasePart", null, zoneId.toString(), generated, UUID.randomUUID());
            for (var part : current.terrain().parts()) {
                if (part.isChunkPart() && part.columns().contains(chunk))
                    return new Action("releasePart", null, zoneId.toString(), part, UUID.randomUUID());
            }
            throw new IllegalArgumentException("此处没有整列时区。请用调谐器选择要释放的三维区域。");
        }
        public boolean createsZone() { return name.equals("createBox") || name.equals("create"); }
    }

    private View view = View.EMPTY;
    private String selection = "";
    private Action confirmation;
    private final ZoneBounds draft;
    private Action boxSubmission;

    public ZonePanelState() { this(null); }

    public ZonePanelState(ZoneBounds draft) {
        if (draft != null && !draft.isBlockBox()) throw new IllegalArgumentException("无效方块盒草稿");
        this.draft = draft;
    }

    public void update(View view) {
        var previous = this.view;
        this.view = view;
        // Once registered, a later create (including after cancel) must get a fresh save directory.
        if (view.box() != null) boxSubmission = null;
        if (!view.boundTarget().isEmpty()) {
            selection = view.boundTarget();
        } else if (selected() == null || !selected().ready() && draft == null) {
            selection = "";
        }
        if (confirmation != null && confirmation.createsZone()
                && (selected() == null || !selected().ready() || !confirmation.value().equals(selection)))
            confirmation = null;
        if (confirmation != null && (!previous.columns().equals(view.columns())
            || !previous.boundTarget().equals(view.boundTarget()) || !sameAreas(previous.box(), view.box()))) confirmation = null;
        if (confirmation != null && confirmation.basis() != null
                && (view.box() == null || confirmation.basis().revision() != view.box().revision()))
            confirmation = null;
        if (confirmation != null && confirmation.name().equals("cancelBox")
            && (view.box() == null || !view.box().creating() || !confirmation.value().equals(view.box().id().toString())))
            confirmation = null;
    }

    // Keep an open confirmation tied to the exact areas shown before the refresh.
    private static boolean sameAreas(Box before, Box after) {
        if (before == after) return true;
        if (before == null || after == null || !before.id().equals(after.id())
            || !before.phase().equals(after.phase())) return false;
        if (!before.bounds().generated().equals(after.bounds().generated())) return false;
        var a = before.bounds().terrain().parts();
        var b = after.bounds().terrain().parts();
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++)
            if (a.get(i) != b.get(i) && !a.get(i).writeGeometry().equals(b.get(i).writeGeometry())) return false;
        return true;
    }

    public View view() { return view; }
    public boolean boxMode() { return view.box() != null || draft != null && view.columns().isEmpty(); }
    public ZoneBounds boxBounds() { return view.box() == null ? draft : view.box().bounds(); }
    public Action confirmation() { return confirmation; }

    public Target selected() {
        return view.targets().stream().filter(t -> t.id().equals(selection)).findFirst().orElse(null);
    }

    /** Distinguish copies of the same game version without showing internal instance IDs. */
    public String versionLabel(Target target) {
        String caption = GameVersion.display(target.version(), target.loader());
        var same = view.targets().stream().filter(t -> GameVersion.display(t.version(), t.loader()).equals(caption))
            .map(Target::id).sorted().toList();
        return same.size() < 2 ? caption : caption + " #" + (same.indexOf(target.id()) + 1);
    }

    public void select(Target target) {
        if (target.ready() && view.boundTarget().isEmpty()) {
            confirmation = null;
            selection = target.id();
        }
    }

    public static ChunkKey cell(ChunkKey center, int column, int row) {
        if (column < 0 || column >= GRID_SIZE || row < 0 || row >= GRID_SIZE)
            throw new IllegalArgumentException("Cell outside zone grid");
        int x = center.x + column - RADIUS, z = center.z + row - RADIUS;
        return x < -ChunkKey.LIMIT || x >= ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z >= ChunkKey.LIMIT
            ? null : new ChunkKey(x, z);
    }

    public boolean whole(ChunkKey chunk) {
        return chunk != null && (view.box() == null ? view.columns().contains(chunk)
            : view.box().bounds().wholeColumnAt(chunk.x, chunk.z));
    }

    public boolean partial(ChunkKey chunk) {
        return chunk != null && view.box() != null && view.box().bounds().ownsColumn(chunk.x, chunk.z) && !whole(chunk);
    }

    public boolean canAdd(ChunkKey chunk) {
        if (!Features.ZONE_COLUMN) return false;
        var selected = selected();
        if (!view.hostReady() || selected == null || !selected.ready() || chunk == null || !view.columns().isEmpty()) return false;
        if (view.box() == null) return draft == null;
        var shape = view.box().bounds();
        return "ACTIVE".equals(view.box().phase()) && !shape.ownsColumn(chunk.x, chunk.z)
            && shape.columns().size() < ZoneBounds.MAX_COLUMNS && shape.terrain().parts().size() < ZoneBounds.MAX_COLUMNS;
    }

    public Action toggle(ChunkKey chunk) {
        return whole(chunk) ? remove(chunk) : add(chunk);
    }

    public void requestToggle(ChunkKey chunk) {
        var action = toggle(chunk);
        if (action != null) confirmation = action;
    }

    public void requestRelease(ZoneBounds part) {
        var box = view.box();
        if (view.hostReady() && box != null && box.bounds().terrain().parts().contains(part))
            confirmation = new Action("releasePart", null, box.id().toString(), part, UUID.randomUUID());
    }

    public Action add(ChunkKey chunk) {
        Target selected = selected();
        if (!canAdd(chunk)) return null;
        var action = Action.column(chunk, selected.id(), selected.version(), UUID.randomUUID());
        if (view.box() != null) return action;
        confirmation = action;
        return null;
    }

    public Action remove(ChunkKey chunk) {
        if (!view.hostReady() || !whole(chunk)) return null;
        var release = new Action("unlock", chunk, "");
        var box = view.box();
        return box == null ? release : release.forNativeWorld(box.id(), box.bounds(), null);
    }

    public Action border() {
        return view.hostReady() ? new Action("border", null, view.options().border() ? "off" : "on") : null;
    }

    public Action frameSync() {
        return new Action("frameSync", null, view.options().smooth() ? "strict" : "smooth");
    }

    public Action autoSwitch() {
        return new Action("autoSwitch", null, view.options().autoSwitch() ? "off" : "on");
    }

    public Action terrainMode() {
        if (!view.options().terrainReady() || view.box() == null) return null;
        int next = (TERRAIN_MODES.indexOf(view.options().terrainMode()) + 1) % TERRAIN_MODES.size();
        return new Action("terrainMode", null, TERRAIN_MODES.get(next), null, null, view.box());
    }

    public void requestReconnect() {
        if (!Features.RECONNECT) return;
        Target target = selected();
        if (view.hostReady() && target != null && target.ready() && !view.boundTarget().isEmpty())
            confirmation = new Action("reconnect", null, target.id());
    }

    public void requestUnlockAll() {
        if (!view.hostReady()) return;
        if (view.box() != null && view.box().creating())
            confirmation = new Action("cancelBox", null, view.box().id().toString());
        else if (view.box() != null && !view.box().onlyIndependent() && !"ARCHIVED".equals(view.box().phase()))
            confirmation = new Action("unlockBox", null, "", null, null, view.box());
        else if (!view.columns().isEmpty()) confirmation = new Action("unlockAll", null, "");
    }

    public Action createBox() {
        if (!creationEnabled(draft)) return null;
        var target = selected();
        if (!view.hostReady() || draft == null || view.box() != null || !view.columns().isEmpty() || target == null || !target.ready()) return null;
        if (boxSubmission == null || !target.id().equals(boxSubmission.value())) boxSubmission = Action.createBox(target.id(), draft);
        return boxSubmission;
    }

    public Action confirm() {
        Action action = confirmation;
        confirmation = null;
        return action;
    }

    public void cancel() { confirmation = null; }
}
