package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;

public final class PotionMetadataTest {
    public static void main(String[] args) throws Exception {
        String raw = "{Potion:'water',CustomPotionEffects:[{Id:19,\"forge:id\":'minecraft:poison',"
                + "Amplifier:2b,Duration:600,Ambient:1b,ShowParticles:1b,ShowIcon:1b}],Opaque:[L;4294967297L]}";
        String canonical = PotionMetadata.canonicalize(raw);
        SnbtFields portable = SnbtFields.parse(canonical);
        check("minecraft:water".equals(portable.get("Potion")), "Unqualified potion name did not normalize");
        check("minecraft:poison".equals(effect(portable).get("Id")) && !effect(portable).has("forge:id")
                && !effect(portable).has("ShowIcon"), "Redundant target aliases survived capture");

        for (String target : Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1")) {
            SnbtFields local = SnbtFields.parse(PotionMetadata.project(canonical, target));
            SnbtFields nativeEffect = effect(local);
            check(("1.20.1".equals(target) ? "19" : "19b").equals(nativeEffect.raw("Id")),
                    "Wrong native ID type for " + target);
            boolean forgeId = "1.18.2".equals(target) || "1.20.1".equals(target);
            check(forgeId == nativeEffect.has("forge:id"), "Wrong Forge identity field for " + target);
            check("[L;4294967297L]".equals(local.raw("Opaque")), "Unrelated data changed on " + target);
            check(canonical.equals(PotionMetadata.canonicalize(local.toString())), "Native recapture changed metadata");
        }

        SnbtFields old = SnbtFields.parse(PotionMetadata.project(canonical, "1.12.2"));
        SnbtFields current = effect(old);
        current.raw("Id", "1b");
        current.raw("ShowParticles", "0b");
        old.raw("CustomPotionEffects", "[" + current + "]");
        SnbtFields returned = effect(SnbtFields.parse(PotionMetadata.project(old.toString(), "1.20.1")));
        check("minecraft:speed".equals(returned.get("forge:id")) && !returned.has("ShowIcon")
                && "0b".equals(returned.raw("ShowParticles")), "An old alias or visual flag overrode the live edit");
        old.remove("CustomPotionEffects");
        check(!SnbtFields.parse(PotionMetadata.project(old.toString(), "1.20.1")).has("CustomPotionEffects"),
                "Deleted effects returned");

        String darkness = "{CustomPotionEffects:[{Id:33,Duration:-1,FactorCalculationData:{padding_duration:22},"
                + "ShowParticles:0b,ShowIcon:1b,HiddenEffect:{Id:33,Duration:401}}]}";
        SnbtFields modern = effect(SnbtFields.parse(PotionMetadata.project(darkness, "1.20.1")));
        check("1b".equals(modern.raw("ShowIcon")) && "33".equals(modern.compound("HiddenEffect").raw("Id"))
                && modern.compound("FactorCalculationData").integer("padding_duration", 0) == 22,
                "Distinct modern fields did not project");
        rejected(darkness, "1.18.2");
        rejected("{CustomPotionEffects:[{Id:1b,Duration:-1}]}", "1.18.2");
        rejected("{CustomPotionEffects:[{Id:1b,FactorCalculationData:{padding_duration:22}}]}", "1.18.2");
        rejected("{CustomPotionEffects:[{Id:1b,HiddenEffect:{Duration:400}}]}", "1.12.2");
        rejected("{CustomPotionEffects:[{Id:1b,ShowParticles:0b,ShowIcon:1b}]}", "1.12.2");
        rejected("{CustomPotionEffects:[{Id:1b,ShowParticles:0b}]}", "1.7.10");
        rejected("{CustomPotionEffects:[{Id:1b,CurativeItems:[]}]}", "1.7.10");
        rejected("{CustomPotionColor:16711680}", "1.7.10");
        rejected("{CustomPotionEffects:[{Id:1b,\"forge:id\":'minecraft:poison'}]}", "1.20.1");
        rejected("{CustomPotionEffects:[{Id:1b,HiddenEffect:{Id:2b}}]}", "1.20.1");
        rejected("{CustomPotionEffects:[{Id:'minecraft:glowing'}]}", "1.7.10");
        rejected("{CustomPotionEffects:[{Id:'minecraft:slow_falling'}]}", "1.12.2");

        String legacy = "{NexusLegacyPotionDamage:16385s,CustomPotionEffects:[{Id:1b,ShowParticles:0b}]}";
        check(legacy.equals(PotionMetadata.canonicalize(legacy))
                && legacy.equals(PotionMetadata.project(legacy, "1.7.10")), "Opaque old potion did not round-trip");
        rejected(legacy, "1.20.1");
    }

    private static SnbtFields effect(SnbtFields tag) throws Exception {
        return SnbtFields.parse(SnbtFields.list(tag.raw("CustomPotionEffects")).get(0));
    }

    private static void rejected(String raw, String target) throws Exception {
        try {
            PotionMetadata.project(raw, target);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Unrepresentable potion data became native on " + target + ": " + raw);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
