package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Consumer;

/** A borrowed player is frozen. Only its normal attack method runs, with the sender's elapsed
 * ticks and local equipment modifiers. Never tick the observer or transmit a damage value. */
final class ZoneAttack {
    private final Field ticker, hands, armor;

    ZoneAttack(Class<?> living, String time, String timeSrg, String hand, String handSrg, String worn, String wornSrg) {
        ticker = time == null ? null : field(living,time,timeSrg);
        hands = field(living,hand,handSrg);
        armor = worn == null ? null : field(living,worn,wornSrg);
    }

    private static Field field(Class<?> type, String name, String mapped) {
        for (String key : new String[]{name,mapped}) try {
            Field field = type.getDeclaredField(key);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException ignored) {}
        throw new IllegalStateException("Missing player field " + type.getName() + "." + name);
    }

    int elapsed(Object player) {
        // Classic players have no recharge mechanic.
        if (ticker == null) return ZoneInventoryLoan.MAX_ATTACK_TICKS;
        try { return Math.min(ZoneInventoryLoan.MAX_ATTACK_TICKS,Math.max(0,ticker.getInt(player))); }
        catch (IllegalAccessException e) { throw new IllegalStateException(e); }
    }

    void recover(Object player, int ticks) {
        if (ticker == null || player == null || ticks < 0) return;
        try { ticker.setInt(player,ticks); }
        catch (IllegalAccessException e) { throw new IllegalStateException(e); }
    }

    /** The observer's inventory was already replaced. Its last ticked equipment still
     * describes the modifiers currently applied to the native attribute map. */
    Object previous(Object player, boolean hand, int slot) {
        try {
            Object items = (hand ? hands : armor).get(player);
            return items instanceof List<?> ? ((List<?>)items).get(slot) : ((Object[])items)[slot];
        } catch (IllegalAccessException e) { throw new IllegalStateException(e); }
    }

    Scope borrow(Object player, int ticks) { return new Scope(player,ticks); }

    final class Scope implements AutoCloseable {
        private final Object player;
        private final int original;
        private final ArrayDeque<Runnable> undo = new ArrayDeque<>();

        private Scope(Object player, int ticks) {
            if (ticks < 0 || ticks > ZoneInventoryLoan.MAX_ATTACK_TICKS)
                throw new IllegalArgumentException("Missing or invalid attack clock");
            this.player = player;
            try { original = ticker == null ? 0 : ticker.getInt(player); }
            catch (IllegalAccessException e) { throw new IllegalStateException(e); }
            recover(player,ticks);
        }

        <M> void equip(M previous, M current, Consumer<M> remove, Consumer<M> add) {
            if (previous != null) {
                undo.push(() -> add.accept(previous));
                remove.accept(previous);
            }
            if (current != null) {
                undo.push(() -> remove.accept(current));
                add.accept(current);
            }
        }

        boolean strike(Runnable nativeAttack) {
            nativeAttack.run();
            // A cancelled Forge attack can return before consuming the native clock.
            return ticker == null || elapsed(player) == 0;
        }

        @Override public void close() {
            try {
                while (!undo.isEmpty()) undo.pop().run();
            } finally {
                recover(player,original);
            }
        }
    }
}
