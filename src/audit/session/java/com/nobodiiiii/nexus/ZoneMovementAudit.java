package com.nobodiiiii.nexus;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Physical state is supplied as data, independent of a window or an event queue. */
public final class ZoneMovementAudit {
    public static void main(String[] args) {
        var bindings = List.of("forward", "back", "left", "right", "jump", "sprint", "shift");
        var scans = new int[]{17, 31, 30, 32, 57, 285, 42};
        var offered = new ZoneWindowHandoff.Held(49, List.of(17, 0, 0, 0, 57, 285, 0));
        var physical = new HashSet<>(List.of(17, 57, 285));
        var keys = new HashSet<String>();
        var movement = new ZoneWindowHandoff.Movement<String>(
            (key, scan) -> scans[bindings.indexOf(key)] == scan && physical.contains(scan),
            (key, down) -> { if (down) keys.add(key); else keys.remove(key); });
        movement.begin(offered, bindings);
        if (!keys.equals(Set.of("forward", "jump", "sprint"))) throw new AssertionError("Missing held movement");
        physical.remove(17);
        movement.check();
        physical.add(17);
        movement.check();
        if (!keys.equals(Set.of("jump", "sprint"))) throw new AssertionError("Missing release event left forward latched");
        movement.release(57);
        movement.check();
        if (!keys.equals(Set.of("sprint"))) throw new AssertionError("Release was replayed by stale polling");
        scans[5] = 29;
        movement.check();
        if (!keys.isEmpty() || movement.active()) throw new AssertionError("Rebinding retained the old key");
        physical.remove(57);
        movement.begin(offered, bindings);
        if (!keys.equals(Set.of("forward"))) throw new AssertionError("Rebound or released key transferred");
        keys.add("left");
        movement.clear();
        movement.check();
        if (!keys.equals(Set.of("left"))) throw new AssertionError("Focus loss must clear only inherited movement");
        System.out.println("PASS handoff movement release without an event, native release, rebinding and focus loss");
    }
}
