package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZonePanelState.Action;
import com.nobodiiiii.nexus.zone.ZonePanelState.Target;
import com.nobodiiiii.nexus.zone.ZonePanelState.View;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A click freezes the coordinates. Polling the relay must never retarget a release. */
public final class ZoneTunerPlan {
    private final UUID request = UUID.randomUUID();
    private final UUID existing;
    private final ZoneBounds bounds;
    private final ChunkKey here, clicked;
    private ChunkKey selectedColumn;
    private boolean resolved;
    private List<Target> choices = List.of();
    private Target selected;
    private String problem = "epoch_nexus.tuner.loading";

    public ZoneTunerPlan(ZoneBounds bounds, boolean chunk, UUID existing, ChunkKey clicked) {
        this.bounds = existing == null ? bounds.identified(request, chunk) : bounds;
        this.existing = existing;
        here = chunk ? new ChunkKey(bounds.minChunkX, bounds.minChunkZ) : null;
        this.clicked = clicked;
    }

    public void update(View view) {
        if (!view.hostReady()) {
            problem = view.problem().isBlank() ? "epoch_nexus.gui.transport.offline" : view.problem();
            return;
        }
        if (!resolved && here != null && existing == null) {
            if (view.columns().contains(here)) selectedColumn = here;
            else if (clicked != null && view.columns().contains(clicked)) selectedColumn = clicked;
        }
        resolved = true;
        if (!releasing() && !ZonePanelState.creationEnabled(bounds)) {
            problem = "epoch_nexus.gui.disabled";
            return;
        }
        choices = view.targets().stream().filter(t -> (t.ready() || releasing()) &&
            (view.boundTarget().isEmpty() || view.boundTarget().equals(t.id()))).toList();
        selected = choices.stream().filter(t -> selected != null && t.id().equals(selected.id())).findFirst().orElse(null);
        if (releasing() && !choices.isEmpty()) selected = choices.get(0);
        problem = "";
        var box = view.box();
        if (existing != null) {
            if (box == null || !existing.equals(box.id()) || (bounds.isGeneratedPart()
                    ? !box.bounds().generated().contains(bounds.minChunkX, bounds.minChunkZ)
                    : box.bounds().terrain().parts().stream().noneMatch(p -> p.writeGeometry().equals(bounds.writeGeometry()))))
                problem = "epoch_nexus.tuner.changed";
        } else if (selectedColumn != null) {
            if (!view.columns().contains(selectedColumn)) problem = "epoch_nexus.tuner.changed";
        } else if (!view.columns().isEmpty()) problem = "epoch_nexus.tuner.columns";
        else if (box != null) {
            var parts = new ArrayList<>(box.bounds().terrain().parts());
            parts.add(bounds);
            try {
                var alreadyOwned = box.bounds().cells().inside(bounds);
                ZoneBounds.union(parts).withGenerated(box.bounds().generated()).withCells(box.bounds().cells().subtract(alreadyOwned));
            }
            catch (IllegalArgumentException invalid) { problem = invalid.getMessage(); }
        }
        if (box != null && (box.creating() || "UNLOCKING".equals(box.phase()))) {
            // The persisted phase survives a failed import. It is not proof that a job is running.
            if (!view.problem().isBlank()) problem = view.problem();
            else if (view.targets().stream().noneMatch(t -> t.id().equals(view.boundTarget()) && t.ready()))
                problem = "epoch_nexus.tuner.discover";
            else problem = "epoch_nexus.gui.box_phase." + box.phase();
        }
        if (problem.isEmpty() && choices.isEmpty() && !releasing()) problem = "epoch_nexus.tuner.discover";
    }

    public boolean releasing() { return existing != null || selectedColumn != null; }
    public ChunkKey chunk() { return selectedColumn == null ? here : selectedColumn; }
    public Target selected() { return selected; }
    public String problem() { return problem; }
    public Target displayed() { return selected == null && !choices.isEmpty() ? choices.get(0) : selected; }
    public boolean canCycle() { return !releasing() && !choices.isEmpty(); }
    public void cycle() {
        if (canCycle()) selected = selected == null ? choices.get(0) : choices.get((choices.indexOf(selected) + 1) % choices.size());
    }
    public Action action() {
        if (!problem.isEmpty()) return null;
        if (existing != null) return new Action("releasePart", null, existing.toString(), bounds, request);
        if (selectedColumn != null) return new Action("unlock", selectedColumn, "");
        if (selected == null) return null;
        if (here != null) return Action.column(here, selected.id(), selected.version(), request);
        return new Action("createBox", null, selected.id(), bounds, request);
    }
}
