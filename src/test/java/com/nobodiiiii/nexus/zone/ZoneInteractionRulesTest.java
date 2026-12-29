package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public final class ZoneInteractionRulesTest {
    public static void main(String[] args) throws Exception {
        var bounds = new ZoneBounds(-2, 0, 0, 2, -64, 320);
        check(ZoneInteractionRules.reachesPeer(bounds, 2, 8, -1, 0, 5, 5), "Outside can reach inside");
        check(ZoneInteractionRules.reachesPeer(bounds, -2, 8, 1, 0, 5, Double.POSITIVE_INFINITY), "Inside can reach outside");
        check(!ZoneInteractionRules.reachesPeer(bounds, 2, 8, -1, 0, 5, 1.5), "A nearer native hit occludes the peer");
        check(!ZoneInteractionRules.reachesPeer(bounds, 7, 8, -1, 0, 5, 8), "Out of native reach");
        check(!ZoneInteractionRules.admits(2, 5, 2) && !ZoneInteractionRules.admits(5.01, 5, 8)
            && ZoneInteractionRules.admits(2.9, 5, 3), "Nearest hit and exact reach are authoritative");
        var box = ZoneBounds.blockBox(1, 3, 1, 1, 3, 1);
        check(ZoneInteractionRules.reachesPeer(box, .5, 3.5, 1.5, 1, 0, 0, 2, 2)
            && ZoneInteractionRules.reachesPeer(box, 1.5, 3.5, 1.5, -1, 0, 0, 2, 2), "同列相邻两个格双向越界");
        check(ZoneInteractionRules.reachesPeer(box, 1.5, 5, 1.5, 0, -1, 0, 2, 2)
            && ZoneInteractionRules.reachesPeer(box, 1.5, 2, 1.5, 0, 1, 0, 2, 2), "从顶底进入盒区");
        check(!ZoneInteractionRules.reachesPeer(box, .5, 4, 1.5, 1, 0, 0, 2, 2)
            && !ZoneInteractionRules.reachesPeer(box, 1.5, 5, 1.5, 0, -1, 0, 2, .8)
            && !ZoneInteractionRules.reachesPeer(box, 1.5, 5, 1.5, 0, -1, 0, .8, 2), "盒外平行、阻挡或不可达均拒绝");
        check(ZoneInteractionRules.reachesPeer(box, true, 1.5, 4.1, 1.5, 1, 0, 0, 2, 2),
            "脚属盒内时，盒外眼点的可见射线仍可交给主端");

        var viewport = ZoneInteractionRules.normalize(480, 1920);
        check(ZoneInteractionRules.scale(viewport, 320) == 80 && ZoneInteractionRules.scale(1, 320) < 320, "Logical viewport mapping");
        var cursor = new ZoneScreenWire.Cursor();
        var kind = ZoneScreenWire.Kind.values();
        for (int i = 0; i < kind.length; i++) {
            var event = new ZoneScreenWire.Event(3, 5, i + 1, kind[i], viewport, .5, -1, 256, 0, 1, 1);
            var roundTrip = ZoneScreenWire.Event.read(event.json());
            check(event.equals(roundTrip) && !cursor.accept(roundTrip, 4, 5) && !cursor.accept(roundTrip, 3, 6)
                && cursor.accept(roundTrip, 3, 5) && !cursor.accept(roundTrip, 3, 5), "UI events cannot leave their screen generation or repeat");
        }
        long sample = ZoneScreenWire.sample(5, 21);
        check(ZoneScreenWire.matches(sample, 5) && !ZoneScreenWire.matches(sample, 8) && !ZoneScreenWire.screen(42), "Screen frames share no camera IDs");
        cursor.reset();
        check(cursor.accept(new ZoneScreenWire.Event(3, 6, 1, ZoneScreenWire.Kind.BLUR, 0, 0, 0, 0, 0, 0, 0), 3, 6),
            "Closing a screen releases its input sequence");

        var directory = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "zone-custody-test-");
        var player = UUID.randomUUID();
        var id = UUID.randomUUID();
        try {
            var loan = new ZoneInventoryLoan(directory, id, player, 3);
            var offered = new ZoneInventoryLoan.Inventory("[{Slot:0b,id:\"minecraft:stone\",Count:1b}]", 0);
            var edited = new ZoneInventoryLoan.Inventory("[{Slot:103b,id:\"minecraft:iron_helmet\",Count:1b},"
                + "{Slot:-106b,id:\"minecraft:emerald\",Count:6b}]", 7);
            loan.offer(offered);
            check(loan.claim().inventory().equals(offered) && loan.claim() == null && loan.cancel() == null,
                "A claimed loan cannot be claimed again or rolled back by a disconnect");
            loan.returned(edited, true);
            var reopened = new ZoneInventoryLoan(directory, id, player, 3);
            check(reopened.read().phase() == ZoneInventoryLoan.Phase.RETURNED && reopened.read().inventory().equals(edited),
                "Close receipt preserves the complete native inventory and selected slot across reopen");
            var abandoned = new ZoneInventoryLoan(directory, UUID.randomUUID(), player, 4);
            abandoned.offer(offered);
            check(abandoned.cancel().inventory().equals(offered) && abandoned.claim() == null, "Cancel before target execution returns unchanged custody");
            var edge = new ZonePlayGate.Edge(12,2);
            var attack = new ZoneInventoryLoan(directory, UUID.randomUUID(), player, 4);
            attack.offer(offered,edge,0);
            check(attack.claim(new ZonePlayGate.Edge(12,3))==null && attack.claim(edge).attackTicks()==0
                && attack.claim(edge)==null,"Rapid attacks must keep their zero charge and be claimed only once");
            attack.returned(offered,true,0,false,true);
            check(attack.read().attackSpent(),"Missing attack receipt");
            var block = new ZoneInventoryLoan(directory, UUID.randomUUID(), player, 4);
            block.offer(offered,edge,16);
            block.claim(edge);
            block.returned(offered,true);
            check(!block.read().attackSpent(),"Block mining spent the player's attack clock");
            var stale = new ZoneInventoryLoan(directory, UUID.randomUUID(), player, 4);
            stale.offer(offered,edge,16);
            check(!stale.cancel().attackSpent(),"A stale aim hint is not an attack");
            check(!reopened.read().attackSpent() && reopened.read().attackTicks()==-1,"Ordinary loans carry no attack");
        } finally {
            TestFiles.deleteTree(directory);
        }
        System.out.println("PASS 双向射线与就近遮挡、光标映射、界面序列、排他借用和断线收据");
    }

    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
