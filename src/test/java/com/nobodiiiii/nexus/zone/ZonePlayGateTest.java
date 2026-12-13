package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.protocol.InputEdge;
import com.nobodiiiii.nexus.protocol.InputState;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;

import java.nio.file.Files;
import java.util.List;
import java.util.UUID;

public final class ZonePlayGateTest {
    public static void main(String[] args) throws Exception {
        for (boolean returnedFirst : new boolean[]{false, true})
            for (int release : new int[]{0, 1, 2})
                for (String key : List.of("ESC", "E", "SCANCODE")) cycle(returnedFirst, release, key);
        relay();
        System.out.println("PASS close ordering, held/released/remapped input, two-poll cursor baseline, four ticks and durable exactly-once loan");
    }

    private static void cycle(boolean returnedFirst, int release, String closeKey) throws Exception {
        var gate = new ZonePlayGate();
        var input = new ZonePlayGate.Devices<String>();
        var cursor = new ZonePlayGate.Cursor();
        var right = List.of("mouse-right");
        var close = List.of(closeKey, "close-scan");
        var identity = new ZonePlayGate.Id(UUID.randomUUID(), 4, UUID.randomUUID());
        var opened = new ZonePlayGate.Screen(identity, 7, 12);
        var ticket = new ZonePlayGate.Edge(cursor.generation(), 1);
        check(input.event(right, true, false, false) && gate.begin(identity), "first physical use opens");
        var root = Files.createTempDirectory("close-fence-");
        root.toFile().deleteOnExit();
        var loan = new ZoneInventoryLoan(root, identity.interaction(), UUID.randomUUID(), identity.epoch());
        var chestInHand = new ZoneInventoryLoan.Inventory("chest", 2);
        loan.offer(chestInHand, ticket);
        check(loan.claim(new ZonePlayGate.Edge(0, 2)) == null, "same UUID cannot use a new physical edge");
        check(loan.claim(ticket) != null && loan.claim(ticket) == null, "one native menu for repeated delivery");
        input.fence();
        cursor.invalidate();
        gate.opening(opened);
        long oldCursor = cursor.generation();
        var uiInput = new ZoneScreenWire.Cursor();
        var move = new ZoneScreenWire.Event(4, 12, 2, ZoneScreenWire.Kind.MOVE, .9, .1, 0, 0, 0, 0, 0);
        check(uiInput.accept(move, 4, 12), "the open screen receives the far pointer");
        if (release == 0) input.event(right, false, true, true);
        check(!input.event(close, true, false, true), "close key never falls through to gameplay");
        if (release == 1) input.event(right, false, true, true);
        gate.closing();
        gate.opening(opened);
        var staleClose = new ZoneScreenWire.Event(4, 11, 3, ZoneScreenWire.Kind.CLOSE, .9, .1, 0, 0, 0, 0, 0);
        var closeEvent = new ZoneScreenWire.Event(4, 12, 3, ZoneScreenWire.Kind.CLOSE, .9, .1, 0, 0, 0, 0, 0);
        check(!uiInput.accept(move, 4, 12) && !uiInput.accept(staleClose, 4, 12) && uiInput.accept(closeEvent, 4, 12),
            "heartbeat recovery preserves the same-revision input watermark");
        loan.returned(new ZoneInventoryLoan.Inventory("chest and retrieved item", 2), true, 7);
        if (returnedFirst) gate.returned(identity, loan.read().menu());
        else gate.closed(opened);
        gate.closed(new ZonePlayGate.Screen(identity, 8, 12));
        check(!gate.canRelock(), "one signal or a wrong menu cannot reopen play");
        if (returnedFirst) gate.closed(opened);
        else gate.returned(identity, loan.read().menu());
        gate.opening(opened);
        check(gate.canRelock() && gate.phase() == ZonePlayGate.Phase.CLOSING, "same-revision heartbeat cannot reopen the menu");
        input.fence();
        cursor.relock();
        check(!cursor.current(oldCursor) && cursor.priming(), "old far pointer is discarded");
        long center = cursor.generation();
        check(!cursor.polled() && cursor.polled() && !cursor.current(center), "reordered center callbacks cannot turn");
        gate.baselineReady();
        check(!input.event(right, true, false, gate.blocked()), "new presses within cooldown are discarded");
        for (int i = 0; i < 3; i++) { gate.tick(); check(gate.blocked(), "full cooldown"); }
        gate.tick();
        check(!gate.blocked() && !input.event(right, true, false, false) && !input.event(close, false, false, false),
            "first release must precede any gameplay edge");
        check(!input.event(right, false, true, false) && input.event(right, true, false, false), "only a new press can place or open");
        check(loan.claim(ticket) == null && loan.read().inventory().items().equals("chest and retrieved item"),
            "late delivery cannot place a second chest or debit inventory again");
    }

    private static void relay() {
        var applied = new ZoneHandoffControl.InputCursor();
        applied.arm(4, 80);
        check(!applied.accepts(new InputState(4, 79, 1, 20, 10, 1)), "old focused packet cannot cross the reliable input fence");
        var old = new InputEdge(4, 79, 1, InputEdge.Action.PRESS);
        check(!applied.accepts(old, 81), "late press cannot be replayed with a new snapshot");
        var fresh = new InputState(4, 81, 0, .75, .5, 0);
        check(applied.accepts(fresh), "first legal increment starts at the agreed zero baseline");
        applied.applied(fresh);
        check(!applied.accepts(fresh), "first legal increment applies exactly once");
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
