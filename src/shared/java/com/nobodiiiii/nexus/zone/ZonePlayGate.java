package com.nobodiiiii.nexus.zone;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Client-side recovery of gameplay after a native or relayed screen. */
public final class ZonePlayGate {
    public enum Phase { OPENING, OPEN, CLOSING, COOLDOWN, PLAY }

    public record Id(UUID session, long epoch, UUID interaction) {}
    public record Edge(long generation, long sequence) {
        public Edge {
            if (generation < 0 || sequence < 1) throw new IllegalArgumentException("Invalid physical input edge");
        }
    }
    public record Screen(Id id, int menu, int revision) {
        public Screen {
            if (menu < 0 || revision < 1) throw new IllegalArgumentException("Invalid screen closure identity");
        }
    }

    /** Shared between the native server and the client advertising its screen.
     * A container can be replaced, or close before a screen ever reaches the wire. */
    public static final class Menu {
        public static final long PRESENT_TIMEOUT = 5_000_000_000L;
        private int expected = -1, presented = -1;
        private Object binding;
        private Object view;
        private volatile boolean rejected;
        private boolean finished;
        private long deadline;

        /** A client-only screen has no container binding. It can precede a
         * native menu, but cannot replace one, even when both use ID zero. */
        public synchronized boolean expect(int menu, Object binding) {
            if (finished || binding == null && this.binding != null) return false;
            expected = menu;
            this.binding = binding;
            view = null;
            rejected = false;
            deadline = System.nanoTime() + PRESENT_TIMEOUT;
            return true;
        }

        public boolean present(int menu, Object binding) { return present(menu,binding,null); }

        public synchronized boolean present(int menu, Object binding, Object view) {
            // The server may have rebound the same ID since the client sampled it.
            if (finished || rejected || this.binding != binding || expected != menu || menu < 0) return false;
            this.view = view;
            presented = menu;
            deadline = 0;
            return true;
        }

        public synchronized boolean current(Object view) {
            return !finished && !rejected && view != null && this.view == view;
        }

        /** A failed input stream is terminal only for the exact advertised view.
         * The server still closes its menu and returns the actual loan. */
        public synchronized boolean reject(Object view) {
            if (!current(view)) return false;
            rejected = true;
            return true;
        }

        public boolean rejected() { return rejected; }

        public synchronized boolean expired(long now) {
            return deadline != 0 && now - deadline >= 0;
        }

        public synchronized boolean shown() { return presented >= 0; }

        /** Menu zero can be a real screen. Seal its identity and visibility together. */
        public record Closed(int menu, boolean shown) {}

        public synchronized Closed finish() {
            finished = true;
            binding = null;
            view = null;
            deadline = 0;
            return new Closed(Math.max(0, presented), presented >= 0);
        }
    }

    private Phase phase = Phase.PLAY;
    private Id id;
    private Screen opened, closed;
    private int returned = -1, cooldown;
    private boolean gameplay;

    public Phase phase() { return phase; }
    public Id id() { return id; }
    public boolean blocked() { return phase != Phase.PLAY; }

    /** A gameplay request owns the interaction edge, never the cursor. */
    public boolean placing() { return gameplay && phase == Phase.OPENING; }

    public boolean begin(Id next) { return begin(next, false); }

    public boolean begin(Id next, boolean fromPlay) {
        if (blocked()) return false;
        gameplay = fromPlay;
        id = next;
        phase = Phase.OPENING;
        return true;
    }

    public void opening(Screen screen) {
        if (!screen.id.equals(id) || closed != null && closed.revision >= screen.revision
            || opened != null && opened.revision >= screen.revision || phase == Phase.COOLDOWN || returned >= 0) return;
        opened = screen;
        closed = null;
        phase = Phase.OPEN;
    }

    public void closing() {
        if (phase == Phase.OPEN || phase == Phase.OPENING) phase = Phase.CLOSING;
    }

    public boolean showing(Screen screen) { return phase == Phase.OPEN && screen.equals(opened); }

    public void closed(Screen screen) {
        if (!screen.id.equals(id) || phase == Phase.COOLDOWN) return;
        if (opened != null && !opened.equals(screen) && screen.revision <= opened.revision) return;
        if (closed != null && closed.revision > screen.revision) return;
        closed = screen;
        // The peer can close before its first frame reaches this client.
        // A close notice alone never takes the cursor away from gameplay.
        if (placing()) {
            if (returned == screen.menu) clear();
            return;
        }
        closing();
    }

    public void returned(Id transaction, int menu) {
        if (transaction.equals(id) && menu >= 0 && phase != Phase.COOLDOWN && returned < 0) {
            returned = menu;
            if (placing()) {
                if (menu == 0 || closed != null && closed.menu == menu) clear();
                return;
            }
            closing();
        }
    }

    public boolean canRelock() {
        return phase == Phase.CLOSING && (id.interaction == null ? closed != null
            : returned == 0 && opened == null || returned >= 0 && closed != null && closed.menu == returned);
    }

    public void baselineReady() {
        if (canRelock()) {
            cooldown = 4;
            phase = Phase.COOLDOWN;
        }
    }

    public void tick() {
        if (phase == Phase.COOLDOWN && --cooldown == 0) clear();
    }

    public void clear() {
        phase = Phase.PLAY;
        id = null;
        opened = closed = null;
        returned = -1;
        gameplay = false;
        cooldown = 0;
    }

    /** Aliases for a keystroke are updated together, including its original scancode. */
    public static final class Devices<K> {
        private final Set<K> down = new HashSet<>(), waiting = new HashSet<>();

        /** No release is guaranteed after changing world or window focus during a handoff. */
        public synchronized void clear() { down.clear(); waiting.clear(); }
        public synchronized void fence() { waiting.addAll(down); }
        public synchronized void fence(K key) { waiting.add(key); }
        public synchronized boolean waiting(K key) { return waiting.contains(key); }

        public synchronized boolean event(List<K> aliases, boolean press, boolean release, boolean blocked) {
            boolean held = aliases.stream().anyMatch(down::contains);
            boolean fenced = aliases.stream().anyMatch(waiting::contains);
            if (release) {
                down.removeAll(aliases);
                waiting.removeAll(aliases);
                return !fenced;
            }
            if (press) {
                down.addAll(aliases);
                if (blocked || fenced) waiting.addAll(aliases);
            }
            return !blocked && !fenced && (!press || !held);
        }
    }

    /** Collection and dispatch share a generation. Mode-switch callbacks only prime the baseline. */
    public static final class Cursor {
        private volatile long generation;
        private int polls;

        public long generation() { return generation; }
        public boolean current(long captured) { return captured == generation; }
        public boolean priming() { return polls != 0; }
        public void invalidate() { generation++; polls = 0; }
        public void relock() { generation++; polls = 2; }
        public boolean polled() {
            if (polls == 0 || --polls != 0) return false;
            generation++;
            return true;
        }
    }
}
