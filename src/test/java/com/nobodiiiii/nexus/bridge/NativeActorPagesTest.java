package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

/** A missing or unloaded page, an explicit deletion, a moved UUID and a changed cow share one handoff. */
public final class NativeActorPagesTest {
    private static final class Root {
        final UUID id;
        final int health;
        Root(UUID id,int health) { this.id=id; this.health=health; }
    }

    public static void main(String[] args) {
        Root dormant=new Root(UUID.randomUUID(),1), unchanged=new Root(UUID.randomUUID(),10);
        Root moved=new Root(UUID.randomUUID(),6), cow=new Root(UUID.randomUUID(),10);
        Root arrival=new Root(moved.id,6), hurt=new Root(cow.id,4);
        WorldObjects.ActorChanges<Root> plan=new WorldObjects.ActorChanges<>();
        plan.compare(Collections.singletonList(dormant),null,r->r.id,(a,b)->a.health==b.health);
        plan.compare(Arrays.asList(unchanged,cow),Arrays.asList(unchanged,hurt,arrival),r->r.id,(a,b)->a.health==b.health);
        plan.compare(Collections.singletonList(moved),Collections.emptyList(),r->r.id,(a,b)->a.health==b.health);
        if (!plan.remove.equals(Arrays.asList(cow,moved)) || !plan.add.equals(Arrays.asList(hurt,arrival)))
            throw new AssertionError("Native entity replacement changed an absent or unchanged page, or lost a move");
    }
}
