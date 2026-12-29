package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.MappingControl;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZonePanelState.Action;
import com.nobodiiiii.nexus.zone.ZonePanelState.View;
import com.nobodiiiii.nexus.zone.ZoneTunerPlan;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static com.nobodiiiii.nexus.PanelCanvas.*;

/** One client-thread menu model. Screens own their native widgets, textures and input. */
abstract class ZoneMenu {
    private static final int CREATE_WARNING = 0xffff5555;
    enum Page { GRID, CHUNKS, INSTANCES, STORED, AREAS, OPTIONS, PLAYERS }
    final ZonePanelState state;
    final ZoneMapWidget map = new ZoneMapWidget();
    private final ZonePanelService.Label language;
    private final ZoneTunerPlan plan;
    private final ZoneBounds draft;
    private ZonePanelService.Endpoint received;
    private Page tab;
    private boolean dirty = true, loading, filter;
    private int page, pages, ticks, failureTicks;
    private long query;
    private Action mutation;
    private String eligibility = "", progress = "", failure = "";
    private List<String> stored = List.of();
    Menu menu;

    ZoneMenu(Page tab, ZoneBounds draft, ZoneTunerPlan plan, ZonePanelService.Label language) {
        this.tab = tab;
        this.language = language;
        this.plan = plan;
        this.draft = draft;
        state = new ZonePanelState(plan == null ? draft : null);
    }

    abstract boolean current();
    abstract void close();
    abstract List<String> items();
    abstract ZoneCreation creation();
    abstract ZonePanelService.Endpoint endpoint();
    abstract void switchTo(InventoryTarget version);

    void position(int x, int z, float yaw) { dirty |= map.position(x, z, yaw); }

    void updateStored(List<String> items) {
        if (!items.equals(stored)) { stored = items; dirty = true; }
    }

    void tick(Path game, String problem) {
        if (!problem.equals(eligibility)) {
            eligibility = problem;
            state.cancel();
            dirty = true;
        }
        if (!eligibility.isEmpty()) {
            map.close();
            if (plan != null) close();
            return;
        }
        if (plan == null && state.confirmation() == null && (tab == Page.GRID || tab == Page.CHUNKS)) map.tick();
        else map.close();
        if (tab == Page.STORED && ticks % 8 == 0) updateStored(items());
        if (failureTicks > 0 && --failureTicks == 0) failure = "";
        String next = creation().pending() ? creation().hint() : "";
        if (!progress.equals(next)) { progress = next; dirty = true; }
        if (ticks++ % 16 != 0 || loading || mutation != null && !mutation.name().equals("reconnect")) return;
        var captured = endpoint();
        if (captured == null) return;
        long requested = ++query;
        loading = true;
        CompletableFuture.supplyAsync(() -> {
            try { return ZonePanelService.view(game, captured); }
            catch (Exception error) { throw new CompletionException(error); }
        }).whenComplete((view, error) -> ZoneLocalSession.platform().execute(() -> {
            loading = false;
            if (requested != query || !current() || !captured.equals(endpoint())) return;
            received = error == null ? captured : null;
            if (error == null) {
                state.update(view);
            } else state.update(state.view().unavailable());
            if (plan != null) plan.update(state.view());
            dirty = true;
        }));
    }

    private boolean canChange() { return mutation == null && progress.isEmpty() && state.view().hostReady(); }
    private boolean canCancel() {
        return state.view().hostReady() && (mutation == null || mutation.name().equals("reconnect"));
    }

    private void submit(Action action) {
        if (action == null || !current() || !eligibility.isEmpty()) return;
        boolean setting = ZonePanelState.setting(action.name());
        if (setting ? mutation != null : action.name().equals("cancelBox") ? !canCancel() : !canChange()) return;
        var target = endpoint();
        if (target == null || !target.equals(received)) {
            failure = language.text("epoch_nexus.tuner.changed");
            failureTicks = 120;
            ticks = 0;
            return;
        }
        if (action.createsZone()) {
            creation().start(target, action, plan == null ? action.bounds() : draft, this::close);
            return;
        }
        failure = "";
        query++;
        // A successful action triggers an immediate read. Do not let an old
        // snapshot toggle the same value again while the reply is in flight.
        if (setting || action.name().equals("border")) received=null;
        mutation = action;
        ZonePanelService.submit(target, action).whenComplete((message, error) -> ZoneLocalSession.platform().execute(() -> {
            if (mutation != action) return;
            query++;
            mutation = null;
            ticks = 0;
            dirty = true;
            if (error != null) {
                failure = tr(action.name().equals("reconnect") ? "connect_failed" : "change_failed");
                failureTicks = 120;
                Throwable cause = error;
                while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                if (cause.getMessage() != null && target.equals(endpoint()))
                    ZoneLocalSession.platform().debugMessage(failure + " · " + cause.getMessage());
            } else if (message != null && message.startsWith(MappingControl.PREVIEW_LABEL)) {
                if (ZoneLocalSession.main() == target.coordinator() && ZoneLocalSession.ownsNativePlayer())
                    ZoneLocalSession.platform().debugMessage(message);
                if (current()) close();
            } else if (plan != null && current()) close();
        }));
    }

    void select(Page next) {
        tab = next;
        page = 0;
        filter = false;
        if (next == Page.STORED) updateStored(items());
        dirty = true;
    }

    boolean back() {
        if (state.confirmation() != null) { state.cancel(); dirty = true; }
        else if (tab != Page.GRID && tab != Page.PLAYERS) select(Page.GRID);
        else return false;
        return true;
    }

    boolean scroll(double amount) {
        if (pages < 2 || amount == 0 || state.confirmation() != null) return false;
        page = Math.max(0, Math.min(pages - 1, page + (amount > 0 ? -1 : 1)));
        dirty = true;
        return true;
    }

    boolean wheel(int x, int y, double amount) {
        if (menu != null && tab == Page.GRID && map.zoom(menu.grid, x, y, amount)) { dirty = true; return true; }
        return scroll(amount);
    }

    boolean drag(int x, int y) {
        if (menu == null || !map.drag(menu.grid, x, y)) return false;
        dirty = true;
        return true;
    }

    void click(int index) {
        if (index >= 0 && index < menu.slots.size() && menu.slots.get(index).enabled()) {
            dirty = true;
            menu.actions.get(index).run();
        }
    }

    boolean refresh(int width, int height, boolean init) {
        if (!dirty && !init) return false;
        dirty = false;
        var previous = menu;
        menu = build(width, height);
        return init || previous == null || !previous.slots.equals(menu.slots);
    }

    enum Kind { BUTTON, SELECTED_TAB, MAP_CELL }
    record Slot(int x, int y, int width, int height, String label, boolean enabled, Kind kind) {}
    record Label(String text, int x, int y, int width, int color) {}
    private record Choice(String label, boolean enabled, Runnable action) {}

    static final class Menu {
        final List<Label> labels = new ArrayList<>();
        final List<Slot> slots = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        final int l, t, w, h, x, y, span, step, footer;
        final boolean compact;
        ZoneMapWidget.Grid grid;
        String title, status;
        int statusColor = SOFT;

        Menu(int width, int height) {
            w = Math.min(438, Math.min(width - 12, (height - 8)*3/2));
            h = Math.min(302, Math.min(height - 8, w * 4/5));
            l = (width - w)/2;
            t = (height - h)/2;
            x = l + 8;
            span = w - 16;
            y = t + 50;
            compact = h < 210;
            step = compact ? 21 : 24;
            footer = t + h - 27;
        }

        void line(String text, int at, int color) {
            labels.add(new Label(text, x + span/2, at, span, color));
        }

        void place(int x, int y, int w, int h, Kind kind, Choice choice) {
            slots.add(new Slot(x, y, w, h, choice.label(), choice.enabled(), kind));
            actions.add(choice.action());
        }

        void row(int at, Choice... choices) {
            int stride = (span + 3) / choices.length;
            for (int i = 0; i < choices.length; i++)
                place(x + i*stride, at, i + 1 == choices.length ? span - i*stride : stride - 3, 20, Kind.BUTTON, choices[i]);
        }
    }

    Menu build(int width, int height) {
        var m = new Menu(width,height);
        pages = 1;
        m.title = tr("title");
        m.status = "";
        if (!eligibility.isEmpty()) {
            m.line(language.text(eligibility), m.t + m.h/2, GOLD);
            m.row(m.footer, done());
        } else if (state.confirmation() != null) confirmation(m, state.confirmation());
        else if (plan != null) tuner(m);
        else if (tab == Page.INSTANCES) instances(m);
        else if (tab == Page.PLAYERS) players(m);
        else if (tab == Page.CHUNKS) grid(m, true);
        else {
            var view = state.view();
            boolean live = view.online() && !view.transport().equals("warming");
            var box = view.box();
            m.status = view == View.EMPTY ? tr("loading") : !view.hostReady() ? tr("unavailable")
                : box != null && !"ACTIVE".equals(box.phase()) ? tr("box_phase." + box.phase())
                : live ? tr("source.hidden") : tr("not_connected");
            m.statusColor = live ? MINT : SOFT;
            Page[] tabs = {Page.GRID, Page.AREAS, Page.STORED, Page.OPTIONS};
            String[] names = {"grid","areas","stored","options"};
            for (int i = 0; i < 4; i++) {
                Page page = tabs[i];
                int x = m.x + (m.span + 2)*i/4;
                m.place(x, m.t + 26, m.x + (m.span + 2)*(i+1)/4 - x - 2, 20,
                    page == tab ? Kind.SELECTED_TAB : Kind.BUTTON, new Choice(tr(names[i]), true, () -> {
                        if (page == Page.GRID && tab == page) { map.recenter(); select(Page.CHUNKS); }
                        else select(page);
                    }));
            }
            m.place(m.x + m.span - 20, m.t + 3, 20, 20, Kind.BUTTON, new Choice("×", true, this::close));
            switch (tab) {
                case GRID -> grid(m, false);
                case AREAS -> areas(m);
                case STORED -> stored(m);
                case OPTIONS -> options(m);
                default -> throw new IllegalStateException("Invalid panel page");
            }
        }
        return m;
    }

    private Choice toggle(String label, boolean on, boolean enabled, Runnable action) {
        return new Choice(tr(on ? "option_on" : "option_off", label), enabled, action);
    }

    private void grid(Menu m, boolean expanded) {
        var view = state.view();
        int n = expanded ? ZonePanelState.GRID_SIZE : map.count;
        int y = expanded ? m.t + 29 : m.y;
        int space = expanded ? m.footer - y - 5 : Math.min(m.span/2, m.footer - y - 16);
        int cell = space/n, side = cell*n;
        int x = expanded ? m.x + (m.span - side)/2 : m.x + (m.span/2 - side)/2;
        var g = m.grid = new ZoneMapWidget.Grid(x, y, cell, n, map.center);
        for (int i = 0; i < n*n; i++) {
            var at = g.key(i%n,i/n);
            String text = at == null ? "" : (at.equals(map.here) ? map.arrow() + " " : "") + coordinates(at);
            m.place(x + i%n*cell, y + i/n*cell, cell, cell, Kind.MAP_CELL,
                new Choice(text, at != null, () -> {
                    map.select(at);
                    if (expanded) select(Page.GRID);
                }));
        }
        if (expanded) {
            m.title = tr("grid");
            m.status = tr("pick_chunk");
            m.row(m.footer, backButton());
            return;
        }
        int right = m.x + m.span/2 + 5, w = m.x + m.span - right;
        var at = map.selected;
        var box = view.box();
        boolean ready = mutation == null && received != null && Features.HANDOFF_AUTO;
        m.place(right, m.footer - 47, w, 20, Kind.BUTTON, toggle(tr("auto"), view.options().autoSwitch(),
            ready, () -> submit(state.autoSwitch())));

        Choice action;
        if (box != null && box.creating())
            action = new Choice(tr("box_cancel"), canCancel(), state::requestUnlockAll);
        else if (draft != null && box == null && state.boxMode())
            action = new Choice(tr("box_create"), canChange() && ZonePanelState.creationEnabled(draft)
                && state.selected() != null && state.selected().ready(), () -> submit(state.createBox()));
        else if (map.range() || state.partial(at))
            action = new Choice(tr("show_areas"), true, () -> { select(Page.AREAS); filter = true; });
        else if (at != null && !map.selectedVisible())
            action = new Choice(tr("locate"), true, () -> map.center = at);
        else if (state.whole(at))
            action = new Choice(tr("release_cell"), canChange()
                && (box == null || "ACTIVE".equals(box.phase())), () -> state.requestToggle(at));
        else if (state.selected() == null)
            action = new Choice(tr("instances"), true, () -> select(Page.INSTANCES));
        else action = new Choice(tr("add_cell"), canChange() && state.canAdd(at), () -> state.requestToggle(at));
        m.place(right, m.footer - 24, w, 20, Kind.BUTTON, action);
        m.row(m.footer, new Choice(tr("connections"), true, () -> select(Page.INSTANCES)),
            new Choice(tr(view.options().border() ? "border_on" : "border_off"), received!=null && canChange(), () -> submit(state.border())), done());
    }

    private void instances(Menu m) {
        var view = state.view();
        var targets = view.targets();
        boolean bound = !view.boundTarget().isEmpty();
        boolean online = view.online();
        int count = pageSize(targets.size(), m, m.step);
        m.title = tr("connections");
        if (targets.isEmpty()) m.line(tr(view == View.EMPTY ? "loading" : "no_versions"), m.t + m.h/2 - 8, SOFT);
        for (int i = page * count; i < Math.min((page + 1) * count, targets.size()); i++) {
            var target = targets.get(i);
            String name = state.versionLabel(target);
            Choice choice;
            if (target.id().equals(view.boundTarget()) && online) {
                m.row(m.y + (i % count)*m.step,
                    new Choice(tr("disconnect", name), canChange() && (view.box()!=null || !view.playerOnPeer()),
                        () -> submit(new Action("disconnect", null, ""))),
                    new Choice(language.text("epoch_nexus.legacy.return"), canChange() && view.box()!=null && view.playerOnPeer(),
                        () -> submit(new Action("evacuate", null, ""))));
                continue;
            } else if (target.id().equals(view.boundTarget()) && target.ready()) {
                choice = new Choice(tr("reconnect", name), Features.RECONNECT && canChange(), state::requestReconnect);
            } else {
                String status = switch (target.source()) {
                    case "world" -> "source.world";
                    case "hidden" -> "source.hidden";
                    default -> target.ready() ? "ready" : "source.offline";
                };
                choice = new Choice("Minecraft " + name + "  ·  " + tr(status), !bound && canChange() && target.ready(),
                    () -> { state.select(target); select(Page.GRID); });
            }
            m.row(m.y + (i % count)*m.step, choice);
        }
        m.line(tr(bound ? "bound_help" : "pick_version"), m.t + 31, SOFT);
        m.line(!bound || !online ? language.text("epoch_nexus.tuner.discover") : tr("paired_help"), m.footer - 14, SOFT);
        navigation(m);
    }

    private void players(Menu m) {
        m.title = tr("player_version");
        var targets = ZoneLocalSession.inventoryTargets();
        int count = pageSize(targets.size(),m,m.step);
        if (targets.isEmpty()) m.line(tr("no_versions"),m.t + m.h/2,SOFT);
        for (int i = page*count; i < Math.min((page+1)*count,targets.size()); i++) {
            var target = targets.get(i);
            m.row(m.y + (i%count)*m.step, new Choice(language.text("epoch_nexus.inventory.switch_player",
                target.caption()), ZonePlayerSwitch.available(), () -> switchTo(target)));
        }
        navigation(m);
    }

    private void areas(Menu m) {
        var box = state.view().box();
        var bounds = state.boxBounds();
        List<Choice> entries = new ArrayList<>();
        if (bounds != null) {
            for (var part : bounds.terrain().parts()) {
                if (filter && (part.plotId() != null || part.columns().stream().noneMatch(map::includes))) continue;
                String kind = part.isChunkPart() ? "column" : part.takesMaterials() ? "materials"
                    : part.isWorkArea() ? "work" : part.plotId() != null ? "plot" : "region";
                entries.add(new Choice(tr(kind) + "  ·  " + area(part),
                    canChange() && box != null && "ACTIVE".equals(box.phase()), () -> state.requestRelease(part)));
            }
        }
        for (var at : state.view().columns()) {
            if (!filter || map.includes(at)) entries.add(new Choice(tr("column") + "  ·  " + coordinates(at),
                canChange(), () -> state.requestToggle(at)));
        }
        int generated = bounds == null ? 0 : bounds.generated().size();
        if (filter && generated > 0 && map.selected != null) {
            var start = map.selected;
            var end = map.range() ? map.end : start;
            bounds.generated().forEach(Math.min(start.x,end.x), Math.min(start.z,end.z),
                Math.max(start.x,end.x)+1, Math.max(start.z,end.z)+1,
                (x,z) -> entries.add(generatedColumn(new ChunkKey(x,z),box)));
        }
        int total = entries.size() + (filter ? 0 : generated);
        int count = pageSize(total, m, m.step);
        int stop = Math.min((page+1)*count, total);
        for (int i = page*count; i < Math.min(stop, entries.size()); i++)
            m.row(m.y + (i%count)*m.step, entries.get(i));
        for (int i = Math.max(page*count, entries.size()); i < stop; i++)
            m.row(m.y + (i%count)*m.step, generatedColumn(bounds.generated().at(i - entries.size()),box));
        if (total == 0) {
            boolean individual = bounds != null && bounds.cells().sections().stream().anyMatch(s ->
                !filter || map.includes(new ChunkKey(s.x(), s.z())));
            m.line(tr(individual ? "single_release" : filter ? "no_match" : "no_zones"), m.t + m.h/2, SOFT);
        }
        int kept = bounds == null ? 0 : bounds.retained().size();
        int placed = bounds == null ? 0 : bounds.cells().size() - kept;
        m.line(filter ? tr("filtered") : tr("area_summary", total, kept, placed), m.footer - 14, SOFT);
        navigation(m);
    }

    private Choice generatedColumn(ChunkKey at, ZonePanelState.Box box) {
        return new Choice(tr("generated_column") + "  ·  " + coordinates(at),
            canChange() && box != null && "ACTIVE".equals(box.phase()), () -> state.requestToggle(at));
    }

    private void stored(Menu m) {
        int count = pageSize(stored.size(), m, 15);
        if (stored.isEmpty()) m.line(tr("stored_empty"), m.t + m.h/2, SOFT);
        for (int i = page * count; i < Math.min((page+1)*count, stored.size()); i++) {
            String item = stored.get(i);
            int mark = item.lastIndexOf(" × ");
            String id = mark < 1 ? item : item.substring(0, mark);
            String key = id.replace(':', '.').replace('/', '.');
            String name = language.text("item." + key);
            if (name.equals("item." + key)) name = language.text("block." + key);
            if (name.equals("block." + key)) name = id.substring(id.indexOf(':') + 1).replace('_', ' ');
            int y = m.y + 3 + (i % count)*15;
            m.labels.add(new Label(name, m.x + (m.span - 48)/2, y, m.span - 48, WHITE));
            if (mark > 0) m.labels.add(new Label(item.substring(mark + 1), m.x + m.span - 22, y, 44, LILAC));
        }
        m.line(tr("stored_help"), m.footer - 14, SOFT);
        navigation(m);
    }

    private void options(Menu m) {
        var view = state.view();
        var box = view.box();
        var options = view.options();
        boolean debug = options.debug();
        boolean ready = mutation == null && received != null;
        boolean details = m.h >= 218;
        boolean terrainHelp = m.h >= 240 || !details && m.h >= 200;
        int y = m.y;
        m.row(y, toggle(tr("auto"),options.autoSwitch(), ready && Features.HANDOFF_AUTO, () -> submit(state.autoSwitch())),
            new Choice(tr(options.smooth() ? "sync_smooth" : "sync_strict"), ready, () -> submit(state.frameSync())));
        if (details) m.line(tr(options.smooth() ? "smooth_help" : "strict_help"), y + 24, SOFT);
        y += details ? 42 : 22;
        var level = options.logLevel();
        boolean sessionReady = ready && view.hostReady();
        m.row(y, toggle(tr("debug"), debug, Features.DEBUG_CHAT && sessionReady,
            () -> submit(new Action("debug", null, debug ? "off" : "on"))),
            new Choice(tr("log_level."+level.name().toLowerCase(java.util.Locale.ROOT)), sessionReady,
                () -> submit(new Action("logLevel",null,level.next().name()))),
            new Choice(tr(options.border() ? "border_on" : "border_off"), ready && canChange(), () -> submit(state.border())));
        if (details) m.line(tr("debug_help"), y + 24, SOFT);
        y += details ? 42 : 22;
        boolean terrain = options.terrainReady() && view.online() && box != null && "ACTIVE".equals(box.phase());
        String hint = tr(terrain ? "terrain_help" : Features.ZONE_COLUMN ? "terrain_requires" : "disabled");
        String label = tr("terrain_" + options.terrainMode());
        if (!terrain && m.h < 180) label += " · " + hint;
        m.row(y, new Choice(label, terrain && ready && canChange(), () -> submit(state.terrainMode())));
        if (terrainHelp) m.line(hint, y + 24, SOFT);
        y += terrainHelp ? 42 : 22;
        String key = box != null && box.creating() ? "box_cancel" :
            box != null && box.bounds().terrain().empty() ? "end_inventory" : "release_all";
        var release = new Choice(tr(key), box != null && box.creating() ? canCancel() :
            canChange() && (box == null ? !view.columns().isEmpty() : !box.onlyIndependent()
            && !"ARCHIVED".equals(box.phase()) && !"UNLOCKING".equals(box.phase())), state::requestUnlockAll);
        m.row(y, new Choice(tr("player_version"), view.columns().isEmpty() && ZonePlayerSwitch.available(),
            () -> select(Page.PLAYERS)), release);
        if (m.h >= 180)
            m.line(terrainHelp ? tr(box != null && box.onlyIndependent() ? "single_release" : "map_help") : hint, m.footer - 14, SOFT);
        m.row(m.footer,toggle(tr("entry_wait"), options.waitForZones(), ready,
            () -> submit(new Action("waitForZones",null,options.waitForZones() ? "off" : "on"))),backButton());
    }

    private void confirmation(Menu m, Action action) {
        boolean cancel = action.name().equals("cancelBox");
        boolean connect = action.name().equals("reconnect");
        boolean release = !cancel && !connect && !action.createsZone();
        int generated = action.name().equals("unlockBox") ? state.boxBounds().generated().size() : 0;
        String key = switch (action.name()) {
            case "create", "createBox" -> "confirm_create";
            case "reconnect" -> "confirm_reconnect";
            case "cancelBox" -> "confirm_cancel";
            case "releasePart", "unlock" -> "confirm_release";
            case "unlockBox" -> generated > 0 ? "confirm_generated" : state.boxBounds().terrain().empty() ? "end_inventory" :
                state.boxBounds().terrain().parts().size() == 1 ? "confirm_release" : "confirm_unlock";
            default -> "confirm_unlock";
        };
        int color = release || cancel ? RED : MINT;
        m.status = tr("review");
        m.statusColor = color;
        m.line(tr(key), m.y - 5, color);
        var target = state.selected();
        if (target != null) m.line(tr("zone_version") + "  " + state.versionLabel(target), m.y + 16, WHITE);
        String detail = generated > 0 ? tr("generated_release", generated) :
            action.chunk() != null ? coordinates(action.chunk()) : action.bounds() != null ? area(action.bounds()) :
            state.boxMode() && state.boxBounds().terrain().parts().size() == 1 ? area(state.boxBounds().terrain().parts().get(0)) :
            state.boxMode() ? tr("parts", state.boxBounds().terrain().parts().size()) : tr("chunks", state.view().columns().size());
        m.line(detail, m.y + 32, SOFT);
        if (action.name().equals("unlockBox") && !state.boxBounds().terrain().empty())
            m.line(tr("release_keeps_blocks"), m.footer - 36, GOLD);
        if (action.createsZone()) m.line(tr("create_warning"), m.footer - 23, CREATE_WARNING);
        else if (release) m.line(tr(generated > 0 ? "generated_warning" : "review_hint"), m.footer - 23, GOLD);
        boolean enabled = cancel ? canCancel() : canChange();
        m.row(m.footer, new Choice(language.text("gui.cancel"), true, state::cancel),
            new Choice(language.text("epoch_nexus.tuner.confirm"), enabled, () -> submit(state.confirm())));
    }

    private void tuner(Menu m) {
        var at = plan.chunk();
        var target = plan.displayed();
        String label = target == null ? tr("no_target") : state.versionLabel(target);
        m.title = tr(plan.releasing() ? "box_unlock" : "box_create");
        m.status = tr(at == null ? "region" : "column");
        m.line(at == null ? area(draft) : coordinates(at), m.y - 12, WHITE);
        m.line(at == null ? tr("box_size", draft.maxX - draft.minX, draft.maxY - draft.minY, draft.maxZ - draft.minZ)
            : tr("whole_column"), m.y + 3, LILAC);
        m.row(m.t + m.h/2 - 7, new Choice(plan.canCycle() ? "<   " + label + "   >" : label,
            mutation == null && plan.canCycle(), plan::cycle));
        String problem = plan.problem();
        int hintY = m.footer - 21;
        if (!problem.isEmpty())
            m.line(problem.startsWith("epoch_nexus.") ? language.text(problem) : tr("check_status"), hintY, GOLD);
        else if (plan.releasing()) m.line(language.text("epoch_nexus.tuner.release_note"), hintY, SOFT);
        else if (plan.selected() == null) m.line(language.text("epoch_nexus.tuner.choose"), hintY, SOFT);
        else m.line(tr("create_warning"), hintY, CREATE_WARNING);
        m.row(m.footer, new Choice(language.text("gui.cancel"), mutation == null, this::close),
            new Choice(language.text(plan.releasing() ? "epoch_nexus.tuner.release" : "epoch_nexus.tuner.confirm"),
                received != null && canChange() && plan.action() != null,
                () -> submit(plan.action())));
    }

    private String area(ZoneBounds b) {
        return b.isChunkPart() ? coordinates(new ChunkKey(b.minChunkX, b.minChunkZ))
            : language.text("epoch_nexus.tuner.area", b.minX, b.minY, b.minZ, b.maxX - 1, b.maxY - 1, b.maxZ - 1);
    }

    private int pageSize(int size, Menu m, int step) {
        int count = Math.max(1, (m.footer - 17 - m.y) / step);
        pages = Math.max(1, (size + count - 1) / count);
        page = Math.min(page, pages - 1);
        return count;
    }

    private void navigation(Menu m) {
        if (pages > 1) m.row(m.footer, new Choice("<", page > 0, () -> scroll(1)),
            new Choice((page + 1) + " / " + pages + "  ·  " + language.text("gui.back"), true,this::returnPage),
            new Choice(">", page + 1 < pages, () -> scroll(-1)));
        else m.row(m.footer, backButton());
    }

    private void returnPage() {
        if (tab == Page.PLAYERS) select(Page.OPTIONS);
        else back();
    }

    private Choice backButton() { return new Choice(language.text("gui.back"), true, this::returnPage); }
    private Choice done() { return new Choice(language.text("gui.done"), true, this::close); }
    private String coordinates(ChunkKey at) { return tr("coordinates", at.x, at.z); }
    private static String caption(String version, String loader, int w) {
        return w < 172 || loader == null || loader.isEmpty() || version.contains(loader) ? version : version + " " + loader;
    }
    private String tr(String key, Object... args) { return language.text("epoch_nexus.gui." + key, args); }

    void draw(PanelCanvas c, int mouseX, int mouseY, int focused) {
        var m = menu;
        String status = m.status;
        int color = m.statusColor;
        if (mutation != null || !progress.isEmpty() || ZoneLocalSession.saving()) {
            status = mutation != null ? tr("pending") : !progress.isEmpty() ? language.text(progress) : tr("saving");
            color = GOLD;
        } else if (!failure.isEmpty()) {
            status = failure;
            color = RED;
        }
        if (status.isEmpty()) {
            c.text(m.title, m.x + m.span/2, m.t + 9, m.span, WHITE);
        } else {
            int half = m.span/2;
            String title = m.span >= 342 ? "Epoch Nexus  ·  " + m.title : m.title;
            c.text(title, m.x + half/2, m.t + 9, half - 4, WHITE);
            c.text(status, m.x + half + (half - 24)/2, m.t + 9, half - 24, color);
        }
        for (var a : m.labels) c.text(a.text(), a.x(), a.y(), a.width(), a.color());
        var g = m.grid;
        if (g == null || g.center() == null) return;
        var hover = g.at(mouseX,mouseY);
        if (hover == null && focused >= 0 && focused < m.slots.size()) {
            var s = m.slots.get(focused);
            hover = g.at(s.x(),s.y());
        }
        map.draw(c,g,state,hover);
        if (tab == Page.CHUNKS) return;

        int x = m.x + m.span/2 + 5, w = m.x + m.span - x;
        int bottom = m.footer - 47;
        int h = bottom - m.y;
        int icon = h < 59 ? 0 : Math.min(36, h - 43);
        int mid = x + w/2;
        int a = x + w/4, b = x + 3*w/4;
        if (icon > 0) {
            c.icon("player",a-icon/2,m.y,icon);
            c.icon("zone",b-icon/2,m.y,icon);
            c.text("↔",mid,m.y+(icon-9)/2,12,MINT);
        }
        var view = state.view();
        var local = ZoneLocalSession.platform();
        var target = state.selected();
        int labelY = m.y + icon + (h - icon - 43)/4;
        c.text(tr("player_version"),a,labelY,w/2 - 2,SOFT);
        c.text(tr(view.boundTarget().isEmpty() ? "target_version" : "zone_version"),b,labelY,w/2 - 2,SOFT);
        c.text(local != null && ZoneLocalSession.ownsNativePlayer() ?
            caption(local.version(),local.loader(),w) : "—",a,labelY + 10,w/2 - 2,WHITE);
        c.text(target == null ? "—" : caption(state.versionLabel(target),target.loader(),w),b,labelY + 10,w/2 - 2,WHITE);

        var at = map.selected;
        if (at != null) {
            String kind = state.whole(at) ? "column" : !state.partial(at) ? "main" :
                state.boxBounds().terrain().ownsColumn(at.x,at.z) ? "region" : "individual";
            if (state.boxMode() && view.box() == null) {
                c.text(area(state.boxBounds()),mid,bottom - 22,w - 4,LILAC);
                c.text(tr("create_warning_short"),mid,bottom - 12,w - 4,CREATE_WARNING);
            } else {
                c.text(map.range() ? tr("selection",map.dimensions()) : "X " + at.x + "   Z " + at.z,mid,bottom - 22,w - 3,WHITE);
                c.text(tr(map.range() ? "range_help" : kind),mid,bottom - 12,w - 4,
                    state.whole(at) ? LILAC : state.partial(at) ? 0xff87ecff : SOFT);
            }
        }
        int cy = m.footer - 12, left = m.x, half = m.span/2;
        if (hover != null) c.text(coordinates(hover),left + half/2,cy,half - 2,WHITE);
        else {
            c.text(tr("column"),left + half/6,cy,half/3,LILAC);
            c.text(tr("region"),left + half/2,cy,half/3,0xff87ecff);
            c.text(tr("you"),left + 5*half/6,cy,half/3,GOLD);
        }
    }
}
