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

    private Phase phase = Phase.PLAY;
    private Id id;
    private Screen opened, closed;
    private int returned = -1, cooldown;

    public Phase phase() { return phase; }
    public Id id() { return id; }
    public boolean blocked() { return phase != Phase.PLAY; }

    public boolean begin(Id next) {
        if (blocked()) return false;
        id = next;
        phase = Phase.OPENING;
        return true;
    }

    public void opening(Screen screen) {
        if (!screen.id.equals(id) || closed != null && closed.revision >= screen.revision
            || opened != null && opened.revision > screen.revision || phase == Phase.COOLDOWN) return;
        opened = screen;
        if (phase == Phase.OPENING) phase = Phase.OPEN;
    }

    public void closing() {
        if (phase == Phase.OPEN || phase == Phase.OPENING) phase = Phase.CLOSING;
    }

    public void closed(Screen screen) {
        if (!screen.id.equals(id) || phase == Phase.COOLDOWN) return;
        if (opened != null && !opened.equals(screen)) return;
        if (closed != null && closed.revision > screen.revision) return;
        closed = screen;
        closing();
    }

    public void returned(Id transaction, int menu) {
        if (transaction.equals(id) && menu >= 0 && phase != Phase.COOLDOWN && returned < 0) {
            returned = menu;
            closing();
        }
    }

    public boolean canRelock() {
        return phase == Phase.CLOSING && (id.interaction == null ? closed != null
            : returned == 0 && opened == null || returned > 0 && closed != null && closed.menu == returned);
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
        cooldown = 0;
    }

    /** Aliases for a keystroke are updated together, including its original scancode. */
    public static final class Devices<K> {
        private final Set<K> down = new HashSet<>(), waiting = new HashSet<>();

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
