package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneDigInput;

import java.util.UUID;

import static com.nobodiiiii.nexus.NativeTerrainFixture.check;

final class AttackClockAudit {
    static void run(Object player, boolean classic) {
        ZoneAttack clock = NativeAttack.CLOCK;
        clock.recover(player,11);
        int charged = classic ? ZoneInventoryLoan.MAX_ATTACK_TICKS : 11;
        check(clock.elapsed(player) == charged,"Active player's elapsed ticks");
        int[] equipment = {1};
        RuntimeException interrupted = new RuntimeException("interrupted hit");
        try (ZoneAttack.Scope scope = clock.borrow(player,4)) {
            check(classic || clock.elapsed(player)==4,"Borrowed charge");
            scope.equip(1,6,value -> equipment[0]-=value,value -> equipment[0]+=value);
            check(equipment[0]==6,"Stale observer equipment was counted");
            scope.strike(() -> { throw interrupted; });
        } catch (RuntimeException expected) {
            if (expected != interrupted) throw expected;
        }
        check(clock.elapsed(player)==charged && equipment[0]==1,"Proxy leaked state on exception");
        if (!classic) try (ZoneAttack.Scope scope = clock.borrow(player,4)) {
            check(!scope.strike(() -> {}),"Cancelled attack consumed a charge");
        }

        ZoneLoanSource<Object> source = new ZoneLoanSource<>(player,UUID.randomUUID(),1,null,null,
            AtomicFiles.objectOf("attack",true),100);
        ZoneInventoryLoan.Inventory inventory = new ZoneInventoryLoan.Inventory("[]",0);
        ZonePlayGate.Edge click = new ZonePlayGate.Edge(1,2);
        ZoneInventoryLoan.Entry hit = new ZoneInventoryLoan.Entry(ZoneInventoryLoan.Phase.RETURNED,
            inventory,true,0,click,false,charged,true,ZoneDigInput.Result.END);
        ZoneInventoryLoan.Entry miss = new ZoneInventoryLoan.Entry(ZoneInventoryLoan.Phase.RETURNED,
            inventory,false,0,click,false,charged,false,ZoneDigInput.Result.END);
        check(source.attackRecovery(hit,100)==0 && source.attackRecovery(hit,103)==3 && source.attackRecovery(miss,103)==-1,
            "Only spent attacks should count ticks elapsed in flight");
        System.out.println("PASS attack clock, equipment rollback, cancellation and receipt timing");
    }
}
