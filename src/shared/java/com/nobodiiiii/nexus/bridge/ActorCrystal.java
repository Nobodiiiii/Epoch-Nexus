package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Keeps End crystal visuals with the same live actor while 1.7 cannot express them. */
public final class ActorCrystal {
    public static final String ID = "minecraft:end_crystal";
    public static final String AIR_ONLY = "NexusCrystalAirOnly";
    private static final String VISUALS = "@end_crystal";
    private static final String BEAM = "BeamTarget";
    private static final String BOTTOM = "ShowBottom";
    private static final String IDENTITY = "UUID";

    private ActorCrystal() {}

    public static void translate(WorldObjects.Actor actor, String target, SnbtFields input, SnbtFields carry)
            throws IOException {
        if (!ID.equals(WorldObjects.canonicalType(actor.type, actor.version))) return;

        if ("1.7.10".equals(actor.version)) {
            if (input.has(BEAM) || input.has(BOTTOM)) throw new IOException("1.7 cannot author End crystal visuals");
            SnbtFields saved = carry.compound(VISUALS);
            if (actor.uuid.equals(saved.get(IDENTITY))) {
                saved.remove(IDENTITY);
                validate(saved);
                if (!saved.keys().stream().allMatch(key -> BEAM.equals(key) || BOTTOM.equals(key)))
                    throw new IOException("Unknown End crystal visual field");
                if (!"1.7.10".equals(target)) {
                    input.raw(BEAM, saved.raw(BEAM));
                    input.raw(BOTTOM, saved.raw(BOTTOM));
                    carry.remove(VISUALS);
                }
            } else carry.remove(VISUALS);
        } else {
            validate(input);
            carry.remove(VISUALS);
            if ("1.7.10".equals(target)) {
                SnbtFields saved = new SnbtFields();
                saved.raw(BEAM, input.raw(BEAM));
                if (input.has(BOTTOM) && input.integer(BOTTOM, 1) == 0) saved.raw(BOTTOM, "0b");
                input.remove(BEAM);
                input.remove(BOTTOM);
                if (!saved.empty()) {
                    saved.put(IDENTITY, actor.uuid);
                    carry.raw(VISUALS, saved.toString());
                }
            }
        }

        SnbtFields forge = input.compound("ForgeData");
        if (legacyFire(target) && (!legacyFire(actor.version) || restrictsFire(forge.get(AIR_ONLY), actor.uuid))) {
            forge.put(AIR_ONLY, actor.uuid);
        } else forge.remove(AIR_ONLY);
        input.raw("ForgeData", forge.empty() ? null : forge.toString());
    }

    private static void validate(SnbtFields values) throws IOException {
        if (values.has(BOTTOM) && !values.raw(BOTTOM).matches("[01][bB]"))
            throw new IOException("Invalid End crystal bottom flag");
        if (!values.has(BEAM)) return;
        SnbtFields position = values.compound(BEAM);
        if (position.keys().size() != 3) throw new IOException("Invalid End crystal beam position");
        for (String axis : new String[]{"X", "Y", "Z"}) {
            if (!position.has(axis) || !position.raw(axis).matches("[-+]?(0|[1-9][0-9]*)"))
                throw new IOException("Invalid End crystal beam coordinate " + axis);
            position.integer(axis, 0);
        }
    }

    private static boolean legacyFire(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    public static boolean restrictsFire(String marker, String identity) {
        return identity.equals(marker);
    }
}
