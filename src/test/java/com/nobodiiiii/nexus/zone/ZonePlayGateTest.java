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
        inventory();
        relay();
        leaveWorld();
        System.out.println("PASS close ordering, held/released/remapped input, two-poll cursor baseline, four ticks and durable exactly-once loan");
    }

    private static void leaveWorld() {
        var input = new ZonePlayGate.Devices<String>();
        var mouse = List.of("left");
        var key = List.of("ESC", "scan-1");
        input.event(mouse, true, false, false);
        input.event(key, true, false, true);
        input.fence();
        input.clear();
        check(input.event(mouse, true, false, false) && input.event(key, true, false, false),
            "A missing release in the old world cannot suppress the next session's first input");
    }

    private static void inventory() throws Exception {
        var root = Files.createTempDirectory("native-inventory-");
        try {
            for (boolean reopen : new boolean[]{true, false}) {
                var gate = new ZonePlayGate();
                var identity = new ZonePlayGate.Id(UUID.randomUUID(), 4, UUID.randomUUID());
                var menu = new ZonePlayGate.Screen(identity, 0, 1);
                var edge = new ZonePlayGate.Edge(10, 4);
                var loan = new ZoneInventoryLoan(root, identity.interaction(), UUID.randomUUID(), identity.epoch());
                var initial = new ZoneInventoryLoan.Inventory("same player", 5);
                var edited = new ZoneInventoryLoan.Inventory("creative choice", 8);
                loan.offer(initial, edge);
                check(loan.claimInventory(new ZonePlayGate.Edge(10, 5)) == null, "wrong inventory edge");
                check(gate.begin(identity) && loan.claimInventory(edge).inventory().equals(initial), "inventory loan");
                gate.opening(menu);
                loan.returned(edited, true, 0, reopen);
                var receipt = loan.read();
                check(receipt.reopenLocal() == reopen && receipt.inventory().equals(edited) && loan.claim(edge) == null,
                    "native creative and hotbar return exactly once");
                gate.returned(identity, receipt.menu());
                check(!gate.canRelock(), "menu zero still waits for its visible screen to close");
                gate.closed(menu);
                check(gate.canRelock(), "native inventory released");
            }
            var owner = UUID.randomUUID();
            var id = UUID.randomUUID();
            var sender = new ZoneInventoryLoan(root, id, owner, 6);
            var edge = new ZonePlayGate.Edge(11, 9);
            var original = new ZoneInventoryLoan.Inventory("before edit", 4);
            var stable = new ZoneInventoryLoan.Inventory("last settled native inventory", 7);
            sender.offer(original, edge);
            try (var peer = new ZoneInventoryLoan(root, id, owner, 6)) {
                check(peer.claimInventory(edge).inventory().equals(original), "only the native inventory can claim");
                peer.checkpointInventory(stable);
                check(sender.recoverInventory() == null && sender.cancel() == null, "a disconnected live screen stays authoritative");
            }
            check(sender.recoverInventory().inventory().equals(stable) && sender.recoverInventory() == null,
                "process loss recovers the last settled inventory exactly once");
            var worldAction = new ZoneInventoryLoan(root, UUID.randomUUID(), owner, 6);
            worldAction.offer(original, edge);
            worldAction.claim(edge);
            check(worldAction.recoverInventory() == null && worldAction.read().phase() == ZoneInventoryLoan.Phase.CLAIMED,
                "an incomplete block transaction cannot be rolled back as a screen");
            var gate = new ZonePlayGate();
            var identity = new ZonePlayGate.Id(UUID.randomUUID(), 5, UUID.randomUUID());
            gate.begin(identity);
            gate.returned(identity, 0);
            check(gate.canRelock(), "a normal block click without any GUI has no screen to close");
            gate.clear();
            check(gate.begin(identity, true) && gate.placing(), "native placement without cursor transfer");
            gate.returned(identity, 0);
            check(!gate.blocked(), "no GUI cooldown after a placement");
            gate.begin(identity, true);
            gate.opening(new ZonePlayGate.Screen(identity, 8, 1));
            gate.returned(identity, 8);
            check(gate.blocked() && !gate.placing() && !gate.canRelock(), "a real menu still requires a close receipt");
        } finally { com.nobodiiiii.nexus.bridge.TestFiles.deleteTree(root); }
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
