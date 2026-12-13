package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class DragonActorStateTest {
    public static void main(String[] args) throws Exception {
        WorldObjects.Actor dying = dragon("1.20.1", "Health:0.0f,DeathTime:2s,DragonPhase:9,DragonDeathTime:155");
        dying.dragonState = "{DeathTicks:155,Phase:9,Controller:{Seen:4}}";
        for (String version : new String[]{"1.12.2", "1.16.5", "1.18.2", "1.20.1"}) {
            ActorNbt projection = new ActorNbt(dying, version);
            SnbtFields nativeTag = SnbtFields.parse(projection.input());
            SnbtFields live = SnbtFields.parse(projection.dragonState);
            check(nativeTag.integer("DeathTime", -1) == 2 && nativeTag.integer("DragonPhase", -1) == 9,
                    "Native and ordinary dragon death phases were merged");
            check(live.integer("DeathTicks", -1) == 155 && live.compound("Controller").integer("Seen", -1) == 4,
                    "Live death cursor or controller payload changed in " + version);
            if (DragonActorState.nativeDeath(version))
                check(nativeTag.integer("DragonDeathTime", -1) == 155, "Persisted native death cursor changed");
            else check(!nativeTag.has("DragonDeathTime"), "Target lacks the native persisted death field");
        }
        rejects(dying, "1.7.10");

        WorldObjects.Actor activeOld = dragon("1.12.2", "Health:0.0f,DragonPhase:9");
        rejects(activeOld, "1.12.2");
        activeOld.dragonState = "{DeathTicks:173,Phase:9}";
        SnbtFields resumed = SnbtFields.parse(new ActorNbt(activeOld, "1.20.1").input());
        check(resumed.integer("DragonDeathTime", -1) == 173, "Returning to a newer native writer replayed earlier death ticks");
        activeOld.dragonState = "{DeathTicks:173,Phase:5}";
        rejects(activeOld, "1.20.1");

        WorldObjects.Actor legacy = dragon("1.7.10", "Health:0s,HealF:0.0f,DeathTime:1s");
        rejects(legacy, "1.7.10");
        legacy.dragonState = "{DeathTicks:196}";
        check(SnbtFields.parse(new ActorNbt(legacy, "1.7.10").dragonState).integer("DeathTicks", -1) == 196,
                "Legacy exact timer fell back to its constructor default");
        rejects(legacy, "1.16.5");

        rejects(dragon("1.18.2", "Health:0.0f,DragonPhase:9,DragonDeathTime:200"), "1.20.1");
        rejects(dragon("1.20.1", "Health:3.0f,DragonPhase:11,DragonDeathTime:0"), "1.20.1");
        rejects(dragon("1.20.1", "Health:3.0f,DragonPhase:1b,DragonDeathTime:0"), "1.20.1");

        SnbtFields original = SnbtFields.parse("{id:'minecraft:ender_dragon',Health:12.0f,DragonPhase:4,DragonDeathTime:0}");
        SnbtFields former = new SnbtFields();
        former.put(ActorNbt.CARRY, "{'1.20.1':{DragonPhase:5,DragonDeathTime:155}}");
        original.raw("ForgeData", former.toString());
        WorldObjects.Actor edited = dragon("1.20.1", "Health:12.0f");
        edited.payload = original.toString();
        ActorNbt current = new ActorNbt(edited, "1.20.1");
        SnbtFields currentTag = SnbtFields.parse(current.input());
        check(currentTag.integer("DragonPhase", -1) == 4 && currentTag.integer("DragonDeathTime", -1) == 0
                && current.remainder() == null, "An edited dragon retained a stale phase source");
        check(SnbtFields.parse(current.expected(current.input(), "{Health:12.0f}")).has("DragonPhase"),
                "Native readback skipped the actual current phase");
    }

    private static WorldObjects.Actor dragon(String version, String fields) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = DragonActorState.ID;
        actor.version = version;
        actor.uuid = "2bbff46b-6329-46b2-843a-bc0bbae25fee";
        actor.payload = "{id:'" + ("1.7.10".equals(version) ? "EnderDragon" : actor.type) + "'," + fields + "}";
        return actor;
    }

    private static void rejects(WorldObjects.Actor actor, String target) throws Exception {
        try {
            new ActorNbt(actor, target);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Unverified dragon activated in " + target);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
