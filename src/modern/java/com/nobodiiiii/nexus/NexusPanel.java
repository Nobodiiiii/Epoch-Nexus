package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.NexusScreen.Tab;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZonePanelState.Action;
import com.nobodiiiii.nexus.zone.ZonePanelState.Target;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.resources.language.I18n;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** The same centered menu and native controls on both Forge versions. */
final class NexusPanel {
    private final Minecraft client;
    final ZonePanelState state;
    private Tab tab;
    private boolean loading, dirty = true;
    private Action mutation;
    private int ticks, page, pages, failureTicks;
    private String eligibility = "", progress = "", failure = "";
    private ChunkKey here;
    private int facing;
    private List<String> stored = List.of();
    private Menu menu;
    private final List<Button> buttons = new ArrayList<>();

    NexusPanel(Minecraft client, Tab tab, ZoneBounds draft) {
        this.client = client;
        this.tab = tab;
        state = new ZonePanelState(draft);
    }

    void init(NexusScreen screen) {
        menu = null;
        dirty = true;
        tick();
        refresh(screen);
    }

    void tick() {
        var problem = ZoneUiRuntime.eligibility(client);
        if (!problem.equals(eligibility)) {
            eligibility = problem;
            state.cancel();
            dirty = true;
        }
        if (!eligibility.isEmpty()) return;
        var pos = client.player.chunkPosition();
        position(pos.x, pos.z, client.player.getYRot());
        var next = ZoneTunerClient.creation.pending() ? ZoneTunerClient.creation.hint() : "";
        if (!progress.equals(next)) { progress = next; dirty = true; }
        if (failureTicks > 0 && --failureTicks == 0) { failure = ""; dirty = true; }
        if (tab == Tab.STORED && ticks % 8 == 0) updateStored(ZoneUiRuntime.stored(client));
        if (ticks++ % 16 != 0 || loading) return;
        var game = client.gameDirectory.toPath();
        var endpoint = ZoneUiRuntime.Endpoint.capture(game, client.player.getUUID());
        loading = true;
        CompletableFuture.supplyAsync(() -> {
            try { return ZoneUiRuntime.view(game, endpoint); }
            catch (Exception error) { throw new CompletionException(error); }
        }).whenComplete((view, error) -> client.execute(() -> {
            loading = false;
            if (client.player == null || !endpoint.equals(ZoneUiRuntime.Endpoint.capture(game, client.player.getUUID()))) return;
            if (error == null) state.update(view);
            else {
                var last = state.view();
                state.update(new ZonePanelState.View(last.targets(), last.columns(), last.boundTarget(),
                    "error", "epoch_nexus.gui.unavailable", last.border(), false, last.box()));
            }
            if (state.boxMode() && tab == Tab.CHUNKS) select(Tab.GRID);
            dirty = true;
        }));
    }

    void position(int x, int z, float yaw) {
        int direction = Math.floorMod(Math.round(yaw / 90f), 4);
        if (here == null || here.x != x || here.z != z || facing != direction) {
            here = new ChunkKey(x, z);
            facing = direction;
            dirty = true;
        }
    }

    void updateStored(List<String> items) {
        if (!items.equals(stored)) { stored = items; dirty = true; }
    }

    private boolean canCancelCreation() {
        return mutation == null || mutation.name().equals("reconnect");
    }

    private boolean canChange() {
        return mutation == null && !ZoneTunerClient.creation.pending() && state.view().hostReady();
    }

    private void submit(Action action) {
        if (action == null || !ZoneUiRuntime.eligibility(client).isEmpty()) return;
        if (action.name().equals("cancelBox") ? !canCancelCreation() : !canChange()) return;
        var endpoint = ZoneUiRuntime.Endpoint.capture(client.gameDirectory.toPath(), client.player.getUUID());
        if (action.createsZone()) {
            ZoneTunerClient.creation.start(endpoint, action, action.bounds(), () -> client.setScreen(null));
            return;
        }
        failure = "";
        mutation = action;
        ZoneUiRuntime.submit(endpoint, action).whenComplete((message, error) -> client.execute(() -> {
            if (mutation != action) return;
            mutation = null;
            if (error != null) {
                failure = action.name().equals("reconnect") ? "epoch_nexus.gui.connect_failed" : "epoch_nexus.gui.change_failed";
                failureTicks = 80;
            }
            ticks = 0;
            dirty = true;
        }));
    }

    private void select(Tab next) {
        tab = next;
        page = 0;
        if (next == Tab.STORED) stored = ZoneUiRuntime.stored(client);
        dirty = true;
    }

    boolean back() {
        if (state.confirmation() != null) { state.cancel(); dirty = true; }
        else if (tab != Tab.GRID) select(Tab.GRID);
        else return false;
        return true;
    }

    boolean scroll(double amount) {
        if (pages < 2 || amount == 0 || state.confirmation() != null) return false;
        page = Math.max(0, Math.min(pages - 1, page + (amount > 0 ? -1 : 1)));
        dirty = true;
        return true;
    }

    private record Choice(String label, boolean enabled, Runnable action) {}
    record Slot(int x, int y, int width, int height, String label, boolean enabled) {}
    record Label(String text, int y, int color) {}

    // Keep widget focus and keyboard navigation across identical background refreshes.
    static final class Menu {
        final List<Label> labels = new ArrayList<>();
        final List<Slot> slots = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        final List<String> lines = new ArrayList<>();
        final List<Choice[]> rows = new ArrayList<>();
        String title;
        int gridY;

        void row(Choice... choices) { rows.add(choices); }

        void place(int x, int y, int w, int h, Choice choice) {
            slots.add(new Slot(x, y, w, h, choice.label(), choice.enabled()));
            actions.add(choice.action());
        }

        void center(int width, int height) {
            int w = Math.min(240, width - 24), x = (width - w) / 2;
            int y = (height - 22 - lines.size() * 14 - rows.size() * 24) / 2;
            labels.add(new Label(title, y, 0xffffff));
            y += 20;
            for (var line : lines) {
                labels.add(new Label(line, y, 0xdddddd));
                y += 14;
            }
            y += 6;
            for (var row : rows) {
                int step = (w + 4) / row.length;
                for (int i = 0; i < row.length; i++)
                    place(x + i * step, y, i + 1 == row.length ? w - i * step : step - 4, 20, row[i]);
                y += 24;
            }
        }
    }

    void refresh(NexusScreen screen) {
        if (!dirty) return;
        dirty = false;
        var previous = menu;
        menu = build(screen.width, screen.height);
        if (previous != null && previous.slots.equals(menu.slots)) return;
        screen.clearButtons();
        buttons.clear();
        for (int i = 0; i < menu.slots.size(); i++) {
            int index = i;
            var slot = menu.slots.get(i);
            var button = screen.button(slot.x(), slot.y(), slot.width(), slot.height(), slot.label(), b -> {
                dirty = true;
                menu.actions.get(index).run();
            });
            button.active = slot.enabled();
            buttons.add(button);
        }
    }

    void labels(ZoneTunerScreen.CenteredText text) {
        for (var line : menu.labels) text.draw(line.text(), line.y(), line.color());
        if (menu.gridY != 0) {
            var at = here;
            for (int i = 0; i < ZonePanelState.GRID_SIZE * ZonePanelState.GRID_SIZE; i++) {
                if (buttons.get(i).isHoveredOrFocused()) { at = cell(i); break; }
            }
            if (at != null) text.draw(coordinates(at) + " · " + tr(state.view().columns().contains(at) ? "special" : "main"),
                menu.gridY, 0xdddddd);
        }
    }

    Menu build(int width, int height) {
        var m = new Menu();
        pages = 1;
        m.title = tr("title");
        if (!eligibility.isEmpty()) {
            m.lines.add(NexusScreen.text(eligibility).getString());
            m.row(done());
        } else if (state.confirmation() != null) confirmation(m, state.confirmation());
        else if (tab == Tab.STORED) stored(m, height);
        else if (tab == Tab.INSTANCES) instances(m, height);
        else if (tab == Tab.CHUNKS) {
            grid(m, width, height);
            return m;
        } else home(m);
        m.center(width, height);
        return m;
    }

    private void home(Menu m) {
        var view = state.view();
        var selected = state.selected();
        var box = view.box();
        boolean change = canChange();
        boolean ready = selected != null && selected.ready();
        boolean choosing = view.boundTarget().isEmpty();
        boolean peer = ZoneUiRuntime.managesBoxAsPeer();
        var host = ZoneLocalSession.main();
        boolean connected = host != null && host.online();
        if (view == ZonePanelState.View.EMPTY) {
            m.lines.add(progress.isEmpty() ? tr("loading") : NexusScreen.text(progress).getString());
            m.row(done());
            return;
        }
        if (state.boxMode()) describe(m, state.boxBounds());
        else if (here != null) m.lines.add(coordinates(here));
        if (!failure.isEmpty()) m.lines.add(NexusScreen.text(failure).getString());
        else if (mutation != null) m.lines.add(tr(mutation.name().equals("reconnect") ? "connecting" : "pending"));
        else if (!progress.isEmpty()) m.lines.add(NexusScreen.text(progress).getString());
        else if (!view.hostReady()) m.lines.add(tr("unavailable"));
        else if (!view.problem().isBlank() && box != null && box.creating()) m.lines.add(tr("create_failed"));
        else if (box != null && (box.creating() || box.phase().equals("UNLOCKING")))
            m.lines.add(tr("box_phase." + box.phase()));
        else if (choosing && view.targets().isEmpty()) m.lines.add(tr("no_versions"));

        if (choosing) {
            if (!view.targets().isEmpty())
                m.row(new Choice(selected == null ? tr("instances") : version(selected), change, () -> select(Tab.INSTANCES)));
        } else if (peer && selected != null) m.lines.add(version(selected));
        else if (selected != null) m.row(connection(selected, connected));

        if (state.boxMode()) {
            if (box == null) m.row(new Choice(tr("box_create"), change && ready, () -> submit(state.createBox())));
            else if (box.creating()) m.row(new Choice(tr("box_cancel"), view.hostReady() && canCancelCreation(), state::requestUnlockAll));
            else m.row(new Choice(tr(box.bounds().parts().size() == 1 ? "box_unlock" : "release_all"),
                change && !box.phase().equals("ARCHIVED") && !box.phase().equals("UNLOCKING"), state::requestUnlockAll));
        } else if (here != null) {
            boolean removing = view.columns().contains(here);
            var chunk = here;
            m.row(new Choice(tr(removing ? "remove" : "add"), change && (removing || ready), () -> submit(state.toggle(chunk))),
                new Choice(tr("grid"), true, () -> select(Tab.CHUNKS)));
            if (!view.columns().isEmpty()) m.row(new Choice(tr("release_all"), change, state::requestUnlockAll));
        }
        m.row(new Choice(tr(view.border() ? "border_on" : "border_off"), change, () -> submit(state.border())),
            new Choice(tr("stored"), true, () -> select(Tab.STORED)));
        m.row(done());
    }

    private Choice connection(Target target, boolean connected) {
        if (connected) return new Choice(tr("disconnect", state.versionLabel(target)), canChange(),
            () -> submit(new Action("disconnect", null, "")));
        return new Choice(target.ready() ? tr("reconnect", state.versionLabel(target)) : availability(target),
            canChange() && target.ready(), state::requestReconnect);
    }

    private static String area(ZoneBounds b) {
        return b.isChunkPart() ? coordinates(new ChunkKey(b.minChunkX, b.minChunkZ))
            : NexusScreen.text("epoch_nexus.tuner.area", b.minX, b.minY, b.minZ, b.maxX - 1, b.maxY - 1, b.maxZ - 1).getString();
    }

    private void describe(Menu m, ZoneBounds bounds) {
        if (bounds.parts().size() == 1) {
            m.lines.add(area(bounds));
            if (!bounds.isChunkPart())
                m.lines.add(tr("box_size", bounds.maxX - bounds.minX, bounds.maxY - bounds.minY, bounds.maxZ - bounds.minZ));
            return;
        }
        m.lines.add(tr("parts", bounds.parts().size()));
        long blocks = bounds.parts().stream().mapToLong(p -> (long) (p.maxX - p.minX) * (p.maxY - p.minY) * (p.maxZ - p.minZ)).sum();
        m.lines.add(tr("box_total", blocks, bounds.carrierColumns().size()));
    }

    private void confirmation(Menu m, Action action) {
        m.title = tr(switch (action.name()) {
            case "create" -> "confirm_create";
            case "reconnect" -> "confirm_reconnect";
            case "cancelBox" -> "confirm_cancel";
            case "unlockBox" -> state.boxBounds().parts().size() == 1 ? "confirm_release" : "confirm_unlock";
            default -> "confirm_unlock";
        });
        if (action.chunk() != null) m.lines.add(coordinates(action.chunk()));
        if (action.createsZone() || action.name().equals("reconnect")) {
            if (state.selected() != null) m.lines.add(version(state.selected()));
        } else if (!action.name().equals("cancelBox")) {
            if (state.boxMode() && state.boxBounds().parts().size() == 1) m.lines.add(area(state.boxBounds()));
            else m.lines.add(state.boxMode() ? tr("parts", state.boxBounds().parts().size()) : tr("chunks", state.view().columns().size()));
        }
        boolean enabled = action.name().equals("cancelBox") ? state.view().hostReady() && canCancelCreation() : canChange();
        m.row(new Choice(NexusScreen.text("gui.yes").getString(), enabled, () -> submit(state.confirm())),
            new Choice(NexusScreen.text("gui.no").getString(), true, state::cancel));
    }

    private void instances(Menu m, int height) {
        m.title = tr("instances");
        var view = state.view();
        var targets = view.targets();
        if (targets.isEmpty()) m.lines.add(tr(view == ZonePanelState.View.EMPTY ? "loading" : "no_versions"));
        int count = pageSize(targets.size(), height, 24);
        for (int i = page * count; i < Math.min((page + 1) * count, targets.size()); i++) {
            var target = targets.get(i);
            if (target.id().equals(view.boundTarget()) && !ZoneUiRuntime.managesBoxAsPeer()) {
                var host = ZoneLocalSession.main();
                m.row(connection(target, host != null && host.online()));
            } else m.row(new Choice(availability(target), canChange() && target.ready() && view.boundTarget().isEmpty(), () -> {
                state.select(target);
                select(Tab.GRID);
            }));
        }
        navigation(m);
    }

    private String version(Target target) {
        return "Minecraft " + state.versionLabel(target);
    }

    private String availability(Target target) {
        String label = version(target);
        if (target.ready() && !target.source().equals("hidden")) return label;
        return label + " · " + tr(switch (target.source()) {
            case "world" -> "source.world";
            case "hidden" -> "source.hidden";
            default -> "source.offline";
        });
    }

    private void stored(Menu m, int height) {
        m.title = tr("stored");
        if (stored.isEmpty()) m.lines.add(tr("stored_empty"));
        int count = pageSize(stored.size(), height, 14);
        for (int i = page * count; i < Math.min((page + 1) * count, stored.size()); i++)
            m.lines.add(itemName(stored.get(i)));
        navigation(m);
    }

    private static String itemName(String entry) {
        int split = entry.lastIndexOf(" × ");
        if (split < 1) return entry;
        String id = entry.substring(0, split), suffix = entry.substring(split);
        String key = id.replace(':', '.').replace('/', '.');
        for (String prefix : List.of("item.", "block.")) if (I18n.exists(prefix + key)) return I18n.get(prefix + key) + suffix;
        return id.substring(id.indexOf(':') + 1).replace('_', ' ') + suffix;
    }

    private int pageSize(int size, int height, int step) {
        int count = Math.max(1, Math.min(10, (height - 96) / step));
        pages = Math.max(1, (size + count - 1) / count);
        page = Math.min(page, pages - 1);
        return count;
    }

    private void navigation(Menu m) {
        if (pages > 1) {
            m.title += "  " + (page + 1) + " / " + pages;
            m.row(new Choice("<", page > 0, () -> scroll(1)), new Choice(">", page + 1 < pages, () -> scroll(-1)));
        }
        m.row(backButton());
    }

    private ChunkKey cell(int index) {
        return ZonePanelState.cell(here, index % ZonePanelState.GRID_SIZE, index / ZonePanelState.GRID_SIZE);
    }

    private void grid(Menu m, int width, int height) {
        int n = ZonePanelState.GRID_SIZE;
        int size = Math.min(20, Math.min(width - 24, height - 64) / n);
        int x = (width - size * n) / 2, y = (height - size * n) / 2 + 4;
        m.labels.add(new Label(tr("grid"), y - 32, 0xffffff));
        m.gridY = y - 16;
        boolean ready = state.selected() != null && state.selected().ready();
        for (int i = 0; i < n * n; i++) {
            var at = cell(i);
            boolean occupied = at != null && state.view().columns().contains(at);
            String label = here.equals(at) ? List.of("↓", "←", "↑", "→").get(facing) : occupied ? "■" : "";
            if (occupied) label = "§a" + label;
            m.place(x + i % n * size, y + i / n * size, size, size, new Choice(label,
                at != null && canChange() && (occupied || ready), () -> submit(state.toggle(at))));
        }
        m.place(x, y + size * n + 6, size * n, 20, backButton());
    }

    private Choice backButton() { return new Choice(NexusScreen.text("gui.back").getString(), true, this::back); }
    private Choice done() { return new Choice(NexusScreen.text("gui.done").getString(), true, () -> client.setScreen(null)); }
    private static String coordinates(ChunkKey at) { return tr("coordinates", at.x, at.z); }
    private static String tr(String key, Object... args) { return NexusScreen.text("epoch_nexus.gui." + key, args).getString(); }
}
