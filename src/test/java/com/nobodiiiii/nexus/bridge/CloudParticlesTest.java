package com.nobodiiiii.nexus.bridge;

public final class CloudParticlesTest {
    public static void main(String[] args) throws Exception {
        preserveAliasAndUnusedParameters();
        barrierVersions();
        nativeArguments();
        refuseInexactEquivalents();
    }

    private static void preserveAliasAndUnusedParameters() throws Exception {
        ActorNbt out = cloud("1.12.2", "1.20.1",
                "{Particle:'depthsuspend',ParticleParam1:-2147483648,ParticleParam2:2147483647}", null);
        SnbtFields modern = transported(out);
        check("minecraft:mycelium".equals(modern.get("Particle")) && !modern.has("ParticleParam1")
                && !modern.has("ParticleParam2"), "Legacy particle alias or unused arguments leaked into the modern option");
        ActorNbt between = cloud("1.20.1", "1.16.5", modern.toString(), null);
        ActorNbt back = cloud("1.16.5", "1.12.2", transported(between).toString(), null);
        SnbtFields restored = SnbtFields.parse(back.input());
        check("depthsuspend".equals(restored.get("Particle")) && restored.integer("ParticleParam1", 0) == Integer.MIN_VALUE
                && restored.integer("ParticleParam2", 0) == Integer.MAX_VALUE && back.remainder() == null,
                "Returning to legacy did not restore its matching alias and retired arguments");

        modern.put("Particle", "minecraft:flame");
        ActorNbt edited = cloud("1.20.1", "1.12.2", modern.toString(), null);
        SnbtFields active = SnbtFields.parse(edited.input());
        check("flame".equals(active.get("Particle")) && active.integer("ParticleParam1", -1) == 0
                && active.integer("ParticleParam2", -1) == 0 && edited.remainder() == null,
                "A legacy particle or its arguments overrode the live edit");
        ActorNbt current = cloud("1.18.2", "1.12.2", "{Particle:'minecraft:mycelium'}", null);
        check("townaura".equals(SnbtFields.parse(current.input()).get("Particle")), "No stable reverse name for mycelium");
    }

    private static void barrierVersions() throws Exception {
        SnbtFields fromLegacy = SnbtFields.parse(cloud("1.12.2", "1.16.5", "{Particle:'barrier'}", null).input());
        check("minecraft:barrier".equals(fromLegacy.get("Particle")), "1.16 barrier has the wrong registry ID");
        SnbtFields afterUpgrade = SnbtFields.parse(cloud("1.16.5", "1.20.1", fromLegacy.toString(), null).input());
        check("minecraft:block_marker minecraft:barrier".equals(afterUpgrade.get("Particle")), "Barrier marker lost block identity");
        SnbtFields afterDowngrade = SnbtFields.parse(cloud("1.20.1", "1.16.5", afterUpgrade.toString(), null).input());
        check("minecraft:barrier".equals(afterDowngrade.get("Particle")), "Barrier marker did not return to 1.16");
        SnbtFields back = SnbtFields.parse(cloud("1.18.2", "1.12.2", afterUpgrade.toString(), null).input());
        check("barrier".equals(back.get("Particle")), "Barrier marker did not return to legacy");
    }

    private static void nativeArguments() throws Exception {
        String command = "minecraft:block minecraft:oak_stairs[shape=straight,facing=west,half=bottom]";
        ActorNbt out = cloud("1.12.2", "1.20.1", "{Particle:'blockcrack',ParticleParam1:123,ParticleParam2:721}", command);
        check(command.equals(SnbtFields.parse(out.input()).get("Particle")),
                "Verified legacy block option did not reach the modern native field");
        String reordered = "minecraft:block minecraft:oak_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]";
        out.confirmCloudParticle(command,reordered);
        SnbtFields modern = transported(out);
        modern.put("Particle", reordered);
        ActorNbt back = cloud("1.20.1", "1.12.2", modern.toString(), null);
        SnbtFields old = SnbtFields.parse(back.input());
        check(reordered.equals(back.particle) && !old.has("Particle") && !old.has("ParticleParam1")
                && old.integer("ParticleParam2", 0) == 721 && back.remainder() == null,
                "Old block argument was not resolved natively or ignored optional value was lost");
        modern.put("Particle", reordered.replace("facing=west", "facing=east"));
        ActorNbt changed = cloud("1.20.1", "1.12.2", modern.toString(), null);
        check(!SnbtFields.parse(changed.input()).has("ParticleParam2") && changed.remainder() == null,
                "Edited block particle kept a stale ignored argument");

        String item = "minecraft:item minecraft:diamond_sword{Damage:17}";
        ActorNbt icon = cloud("1.12.2", "1.16.5", "{Particle:'iconcrack',ParticleParam1:276,ParticleParam2:17}", item);
        check(item.equals(SnbtFields.parse(icon.input()).get("Particle")), "Legacy item option lost damage");
        ActorNbt resolve = cloud("1.16.5", "1.12.2", icon.input(), null);
        check(item.equals(resolve.particle) && !SnbtFields.parse(resolve.input()).has("ParticleParam2"),
                "Legacy item damage did not defer to the native item resolver");
    }

    private static void refuseInexactEquivalents() throws Exception {
        for (String name : new String[]{"blockdust", "reddust", "take", "footstep", "snowshovel", "iconcrack"})
            rejected("1.12.2", "1.20.1", "{Particle:'" + name + "'}", null);
        rejected("1.12.2", "1.20.1", "{Particle:'blockdust'}", "minecraft:block minecraft:stone");
        rejected("1.12.2", "1.20.1", "{Particle:'iconcrack'}", "minecraft:falling_dust minecraft:sand");
        rejected("1.20.1", "1.12.2", "{Particle:'minecraft:dust 0.22 0.44 0.66 1'}", null);
        rejected("1.20.1", "1.12.2", "{Particle:'minecraft:block_marker minecraft:light[level=12]'}", null);
    }

    private static SnbtFields transported(ActorNbt actor) throws Exception {
        SnbtFields data = SnbtFields.parse(actor.input());
        String remainder = actor.remainder();
        if (remainder != null) {
            SnbtFields forge = data.compound("ForgeData");
            forge.put(ActorNbt.CARRY, remainder);
            data.raw("ForgeData", forge.toString());
        }
        return data;
    }

    private static ActorNbt cloud(String source, String target, String payload, String particle) throws Exception {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = "minecraft:area_effect_cloud";
        actor.version = source;
        actor.payload = payload;
        actor.particle = particle;
        return new ActorNbt(actor, target);
    }

    private static void rejected(String source, String target, String payload, String particle) throws Exception {
        try {
            cloud(source,target,payload,particle);
        } catch (java.io.IOException expected) {
            return;
        }
        throw new AssertionError("Unavailable cloud particle became active: " + payload);
    }

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
}
