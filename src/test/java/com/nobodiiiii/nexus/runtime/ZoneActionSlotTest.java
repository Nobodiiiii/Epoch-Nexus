package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Inventory;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Phase;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Edge;
import com.nobodiiiii.nexus.zone.ZoneDigInput;
import com.nobodiiiii.nexus.zone.ZoneDigInput.Result;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;

public final class ZoneActionSlotTest {
    private static final UUID PLAYER = UUID.randomUUID(), SESSION = UUID.randomUUID();
    private static final Edge EDGE = new Edge(2,7);
    private static final Inventory ITEMS = new Inventory("库存☃",2);
    private static ZoneInventoryLoan loan(Path root, UUID id, long epoch) throws Exception {
        var loan = new ZoneInventoryLoan(root,id,PLAYER,epoch);
        loan.useActionSlot(SESSION);
        return loan;
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("nexus-live-slot");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var id = UUID.randomUUID();
            var host = loan(root,id,4);
            var target = loan(root,id,4);
            host.offer(ITEMS,EDGE,17);
            check(target.claim(new Edge(2,8))==null && target.claimInventory(EDGE)==null);
            check(loan(root,id,5).cancel()==null && loan(root,UUID.randomUUID(),4).claim(EDGE)==null);
            check(target.claim(EDGE).inventory().equals(ITEMS) && target.claim(EDGE)==null);
            check(host.cancel()==null && host.read().phase()==Phase.CLAIMED);
            expectRefusal(host::settled);
            var next = loan(root,UUID.randomUUID(),4);
            expectRefusal(() -> next.offer(ITEMS,EDGE));
            var changed = new Inventory("x".repeat(512*1024),5);
            target.returned(changed,true,0,false,true);
            expectRefusal(() -> next.offer(ITEMS,EDGE));
            check(host.read().inventory().equals(changed) && host.read().attackSpent() && host.read().attackTicks()==17);
            host.settled();
            next.offer(ITEMS,EDGE);
            check(host.read()==null && target.cancel()==null && target.claim(EDGE)==null);
            check(next.cancel().inventory().equals(ITEMS));
            next.settled();

            // Settle before any actionResult wake-up. Both the reusable slot
            // and the ordinary column receipt must resume the same cursor.
            var columns = Files.createDirectory(root.resolve("column-world"));
            for (boolean live : new boolean[]{true,false}) for (var outcome : Result.values()) {
                var key = UUID.randomUUID();
                var source = live ? loan(root,key,5) : new ZoneInventoryLoan(columns,key,PLAYER,5);
                var owner = live ? loan(root,key,5) : new ZoneInventoryLoan(columns,key,PLAYER,5);
                var cursor = new ZoneDigInput();
                cursor.start(key,5,2);
                source.offer(ITEMS,EDGE);
                check(owner.claim(EDGE)!=null);
                expectRefusal(() -> owner.returned(ITEMS,false,0,false,false,Result.REMOVED));
                expectRefusal(() -> owner.returned(ITEMS,true,3,false,false,Result.RETARGET));
                owner.returned(ITEMS,true,0,false,false,outcome);
                var receipt = source.read();
                check(receipt.phase()==Phase.RETURNED && receipt.digResult()==outcome && receipt.inventory().equals(ITEMS));
                source.settled();
                cursor.finished(key,receipt.digResult());
                if (outcome==Result.REMOVED)
                    for (int i=0; i<5; i++) check(cursor.tick(true,5,2)==ZoneDigInput.Step.DELAY);
                check(cursor.tick(true,5,2)==(outcome==Result.END ? ZoneDigInput.Step.LOCAL : ZoneDigInput.Step.REPICK));
            }

            for(int n=0; n<128; n++) {
                var key = UUID.randomUUID();
                var source = loan(root,key,5);
                var receiver = loan(root,key,5);
                source.offer(ITEMS,EDGE);
                var go = new CountDownLatch(1);
                var claim = pool.submit(() -> { go.await(); return receiver.claim(EDGE); });
                var cancel = pool.submit(() -> { go.await(); return source.cancel(); });
                go.countDown();
                boolean won = claim.get(3,TimeUnit.SECONDS)!=null;
                check(won != (cancel.get(3,TimeUnit.SECONDS)!=null));
                if (won) receiver.returned(new Inventory(ITEMS.items(),1),true,44);
                var value = source.read();
                check(value.phase()==Phase.RETURNED && value.acted()==won && value.menu()==(won?44:0)
                    && value.inventory().selected()==(won?1:2));
                source.settled();
                check(source.read()==null);
            }
            try (var files=Files.list(root.resolve("inventory-loans"))) {
                var entries=files.toList();
                check(entries.size()==1 && Files.size(entries.get(0))==0);
            }
            System.out.println("PASS mining result and inventory settle together without a wake-up in both storage paths");
            System.out.println("PASS live action slot, epoch and edge fencing, large inventory, 128 cancel/claim races and bounded storage");
        } finally {
            pool.shutdownNow();
            TestFiles.deleteTree(root);
        }
    }

    private interface Operation { void run() throws Exception; }
    private static void expectRefusal(Operation action) throws Exception {
        try { action.run(); throw new AssertionError("expected refusal"); }
        catch (IOException expected) {}
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
