package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The panel's selection, scope view and one-shot confirmation. */
public final class ZonePanelState {
    public static final int GRID_SIZE = 9;
    public static final int RADIUS = GRID_SIZE / 2;

    public record Target(String id, String label, String version, String forge, String source,
                         boolean ready, boolean current, String reason) {}

    public record Box(UUID id, ZoneBounds bounds, String phase) {
        public Box {
            if (id == null || bounds == null || !bounds.isBlockBox()) throw new IllegalArgumentException("无效方块盒");
        }
        public boolean creating() { return "CREATING".equals(phase); }
    }

    public record View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                       String problem, boolean border, boolean hostReady, Box box) {
        public static final View EMPTY = new View(List.of(), Set.of(), "", "offline", "", true, false);
        public View(List<Target> targets, Set<ChunkKey> columns, String boundTarget, String transport,
                    String problem, boolean border, boolean hostReady) {
            this(targets, columns, boundTarget, transport, problem, border, hostReady, null);
        }
        public View {
            targets = List.copyOf(targets);
            columns = Set.copyOf(columns);
        }
    }

    public record Action(String name, ChunkKey chunk, String value, ZoneBounds bounds, UUID request) {
        public Action(String name, ChunkKey chunk, String value) { this(name, chunk, value, null, null); }
        public static Action createBox(String target, ZoneBounds bounds) { return new Action("createBox", null, target, bounds, UUID.randomUUID()); }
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
        this.view = view;
        // Once registered, a later create (including after cancel) must get a fresh save directory.
        if (view.box() != null) boxSubmission = null;
        if (!view.boundTarget().isEmpty()) {
            selection = view.boundTarget();
        } else if (selected() == null || !selected().ready() && draft == null) {
            selection = "";
        }
        if (confirmation != null && confirmation.name().equals("create")
                && (selected() == null || !selected().ready() || !confirmation.value().equals(selection)))
            confirmation = null;
        if (confirmation != null && confirmation.name().equals("unlockBox") && view.box() == null) confirmation = null;
        if (confirmation != null && confirmation.name().equals("cancelBox")
            && (view.box() == null || !view.box().creating() || !confirmation.value().equals(view.box().id().toString())))
            confirmation = null;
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
        var same = view.targets().stream().filter(t -> t.version().equals(target.version()))
            .map(Target::id).sorted().toList();
        return same.size() < 2 ? target.version() : target.version() + " #" + (same.indexOf(target.id()) + 1);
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

    public Action toggle(ChunkKey chunk) {
        return view.columns().contains(chunk) ? remove(chunk) : add(chunk);
    }

    public Action add(ChunkKey chunk) {
        Target selected = selected();
        if (boxMode() || !view.hostReady() || selected == null || !selected.ready() || chunk == null || view.columns().contains(chunk)) return null;
        var action = new Action("create", chunk, selected.id());
        if (!view.columns().isEmpty()) return action;
        confirmation = action;
        return null;
    }

    public Action remove(ChunkKey chunk) {
        return view.hostReady() && view.columns().contains(chunk) ? new Action("unlock", chunk, "") : null;
    }

    public Action border() {
        return view.hostReady() ? new Action("border", null, view.border() ? "off" : "on") : null;
    }

    public void requestReconnect() {
        Target target = selected();
        if (view.hostReady() && target != null && target.ready() && !view.boundTarget().isEmpty())
            confirmation = new Action("reconnect", null, target.id());
    }

    public void requestUnlockAll() {
        if (!view.hostReady()) return;
        if (view.box() != null && view.box().creating())
            confirmation = new Action("cancelBox", null, view.box().id().toString());
        else if (view.box() != null && !"ARCHIVED".equals(view.box().phase()))
            confirmation = new Action("unlockBox", null, "");
        else if (!view.columns().isEmpty()) confirmation = new Action("unlockAll", null, "");
    }

    public Action createBox() {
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
