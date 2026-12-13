package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.List;

public final class ActorEquipmentEffectsTest {
    public static void main(String[] args) throws Exception {
        equipment();
        ordinaryEffects();
        guardedEffects();
        requiredEffects();
    }

    private static void equipment() throws Exception {
        SnbtFields legacy = SnbtFields.parse("{Equipment:[{id:267s,Count:1b},{},{},{},{id:306s,Count:1b}],"
                + "DropChances:[0.2f,0.1f,0.12f,0.13f,0.14f]}");
        ActorEquipment.mapItems(legacy, raw -> {
            SnbtFields fields = SnbtFields.parse(raw);
            String item = fields.integer("id", 0) == 267 ? "minecraft:iron_sword" : "minecraft:iron_helmet";
            fields.put("id", item);
            return fields.toString();
        });
        ActorEquipment.project(legacy, "1.7.10", "1.20.1");
        List<String> hand = SnbtFields.list(legacy.raw("HandItems"));
        List<String> worn = SnbtFields.list(legacy.raw("ArmorItems"));
        check(hand.size() == 2 && hand.get(0).contains("iron_sword") && hand.get(1).equals("{}")
                && worn.size() == 4 && worn.get(3).contains("iron_helmet"), "Equipment slot order changed");
        check("[0.2f,0.085f]".equals(legacy.raw("HandDropChances")) && "[0.1f,0.12f,0.13f,0.14f]".equals(legacy.raw("ArmorDropChances")),
                "Equipment drop chances were attached to the wrong slot");
        ActorEquipment.project(legacy, "1.20.1", "1.7.10");
        check(!legacy.has("ArmorItems") && SnbtFields.list(legacy.raw("Equipment")).get(4).contains("iron_helmet")
                && "[0.2f,0.1f,0.12f,0.13f,0.14f]".equals(legacy.raw("DropChances")), "Equipment did not round-trip");

        SnbtFields offhand = SnbtFields.parse("{HandItems:[{},{id:'minecraft:shield',Count:1b}],ArmorItems:[{},{},{},{}]}");
        reject(() -> ActorEquipment.project(offhand, "1.20.1", "1.7.10"), "A nonempty offhand was stripped");
        SnbtFields offhandDrop = SnbtFields.parse("{HandDropChances:[0.2f,0.1f],ArmorDropChances:[0.1f,0.12f,0.13f,0.14f]}");
        reject(() -> ActorEquipment.project(offhandDrop, "1.12.2", "1.7.10"), "A custom offhand drop chance was stripped");
        reject(() -> ActorEquipment.project(SnbtFields.parse("{Equipment:[{}]}"), "1.7.10", "1.16.5"),
                "Malformed equipment list was accepted");
    }

    private static void ordinaryEffects() throws Exception {
        SnbtFields current = SnbtFields.parse("{ActiveEffects:[{Id:1b,Amplifier:1b,Duration:400,Ambient:0b},"
                + "{Id:5b,Amplifier:0b,Duration:20,Ambient:0b}]}");
        SnbtFields carry = new SnbtFields();
        ActorEffects.project(current, carry, "1.7.10", "1.20.1");
        check("1".equals(first(current).raw("Id")) && "minecraft:speed".equals(first(current).get("forge:id")) && carry.empty(),
                "Ordinary potion effect identity was archived or remained a byte");
        ActorEffects.project(current, carry, "1.20.1", "1.12.2");
        check("1b".equals(first(current).raw("Id")) && !first(current).has("forge:id"), "Legacy potion identity was not restored");

        List<String> effects = SnbtFields.list(current.raw("ActiveEffects"));
        SnbtFields observed = SnbtFields.parse("{ActiveEffects:[" + effects.get(1) + "," + effects.get(0) + "]}");
        ActorEffects.alignExpected(current, observed, "1.12.2");
        check("5b".equals(first(current).raw("Id")), "Native potion effect order was interpreted as changed data");
        reject(() -> ActorEffects.alignExpected(current, new SnbtFields(), "1.12.2"), "Missing active effects passed verification");
    }

    private static void guardedEffects() throws Exception {
        SnbtFields source = SnbtFields.parse("{ActiveEffects:[{Id:1,Amplifier:1b,Duration:400,Ambient:0b,"
                + "ShowParticles:0b,ShowIcon:1b,HiddenEffect:{Id:1,Amplifier:0b,Duration:750,Ambient:0b,"
                + "ShowParticles:1b},FactorCalculationData:{padding_duration:22}}]}");
        SnbtFields carry = new SnbtFields();
        ActorEffects.project(source, carry, "1.20.1", "1.7.10");
        SnbtFields first = first(source);
        check(carry.has(ActorEffects.CARRY) && !first.has("HiddenEffect") && !first.has("FactorCalculationData")
                && !first.has("ShowParticles") && !first.has("ShowIcon") && first.integer("Duration", 0) == 400,
                "Legacy projection lost the active base or tried to load unsupported fields");

        SnbtFields changed = source.copy(), changedCarry = carry.copy(), removed = source.copy(), removedCarry = carry.copy();
        ActorEffects.project(source, carry, "1.7.10", "1.12.2");
        check(first(source).integer("ShowParticles", 1) == 0 && !first(source).has("HiddenEffect") && carry.has(ActorEffects.CARRY),
                "Returning through 1.12.2 did not restore just the newly available field");
        ActorEffects.project(source, carry, "1.12.2", "1.20.1");
        first = first(source);
        check(first.has("HiddenEffect") && first.has("FactorCalculationData") && first.integer("ShowParticles", 1) == 0
                && first.integer("ShowIcon", 0) == 1 && carry.empty(), "Unedited active effect did not recover its full fields");

        SnbtFields shortened = first(changed);
        shortened.number("Duration", 20);
        changed.raw("ActiveEffects", "[" + shortened + "]");
        ActorEffects.project(changed, changedCarry, "1.7.10", "1.20.1");
        check(first(changed).integer("Duration", 0) == 20 && !first(changed).has("HiddenEffect") && changedCarry.empty(),
                "Archived state overrode an edited active effect");
        removed.remove("ActiveEffects");
        ActorEffects.project(removed, removedCarry, "1.7.10", "1.20.1");
        check(!removed.has("ActiveEffects") && removedCarry.empty(), "Cleared active effect was resurrected");
    }

    private static void requiredEffects() throws Exception {
        for (String unsupported : new String[] {"{Id:33,Duration:120}", "{Id:1,Duration:-1}",
                "{Id:1,Duration:20,CurativeItems:[]}"}) {
            SnbtFields current = SnbtFields.parse("{ActiveEffects:[" + unsupported + "]}");
            reject(() -> ActorEffects.project(current, new SnbtFields(), "1.20.1", "1.12.2"),
                    "Target accepted an unsupported effect without a live witness");
        }
    }

    private static SnbtFields first(SnbtFields data) throws Exception {
        return SnbtFields.parse(SnbtFields.list(data.raw("ActiveEffects")).get(0));
    }

    @FunctionalInterface
    private interface Attempt { void run() throws Exception; }

    private static void reject(Attempt attempt, String message) throws Exception {
        try { attempt.run(); }
        catch (IOException | IllegalArgumentException expected) { return; }
        throw new AssertionError(message);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }
}
