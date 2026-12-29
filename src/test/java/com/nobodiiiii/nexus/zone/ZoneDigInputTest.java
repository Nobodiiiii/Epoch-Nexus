package com.nobodiiiii.nexus.zone;

import java.util.UUID;
import static com.nobodiiiii.nexus.zone.ZoneDigInput.Step.*;
import static com.nobodiiiii.nexus.zone.ZoneDigInput.Result.*;

public final class ZoneDigInputTest {
    public static void main(String[] args) {
        var dig = new ZoneDigInput();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        check(dig.tick(true,1,2)==LOCAL);
        dig.start(a,1,2);
        check(dig.tick(true,1,2)==HOLD && dig.tick(false,1,2)==RELEASE);
        dig.finished(a,REMOVED);
        check(dig.tick(true,1,2)==LOCAL);
        dig.start(b,1,2);
        dig.finished(a,RETARGET);
        check(dig.tick(true,1,2)==HOLD);
        check(dig.offer(1,1));
        for (int i=0;i<1000;i++) check(!dig.offer(i,10));
        check(dig.take(a)==null && dig.take(b).yaw()==999 && dig.take(b)==null);
        check(dig.offer(0,0));
        dig.finished(b,REMOVED);
        check(dig.take(b)==null && !dig.offer(1,1));
        for (int i=0;i<5;i++) {
            dig.finished(b,RETARGET);
            check(dig.tick(true,1,2)==DELAY);
        }
        check(dig.tick(true,1,2)==REPICK && dig.tick(true,1,2)==LOCAL);
        dig.start(a,1,2);
        dig.finished(a,RETARGET);
        check(dig.tick(true,1,2)==REPICK);
        dig.start(a,1,2);
        check(dig.offer(2,3));
        check(dig.tick(true,1,3)==RELEASE && dig.take(a)==null);
        dig.start(a,1,2);
        check(dig.tick(true,2,2)==RELEASE);
        dig.start(a,1,2);
        dig.finished(a,END);
        check(dig.tick(true,1,2)==LOCAL);
        var eye = new ZoneUse.Point(0,65,0);
        var ray = new ZoneUse.Ray(new ZoneUse.Point(0,64,0),eye,ZoneUse.direction(15,30),15,30,5,3,4);
        check(ray.equals(ZoneUse.Ray.read(ray.hold(1))));
        System.out.println("PASS held block dig, native cooldown, retarget, stale result, release, tool, epoch and fresh ray");
    }
    private static void check(boolean what) { if (!what) throw new AssertionError(); }
}
