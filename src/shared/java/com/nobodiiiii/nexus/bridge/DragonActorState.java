package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Exact native dragon phase and death cursor, independent of the living entity's DeathTime. */
public final class DragonActorState {
    public static final String ID = "minecraft:ender_dragon";
    public static final String PHASE = "Phase";
    public static final String DEATH_TICKS = "DeathTicks";
    public static final String FIGHT_BOUND = "FightBound";
    public static final String FIGHT_ATTACHED = "FightAttached";
    public static final String NATIVE_PHASE = "DragonPhase";
    public static final String NATIVE_DEATH = "DragonDeathTime";
    public static final int DEATH_END = 200;
    private static final int HOVERING = 10;
    private static final List<String> VERSIONS = Arrays.asList("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");

    private DragonActorState() {}

    public static boolean isDragon(String id) { return ID.equals(id); }

    static boolean phaseEra(String version) { return !"1.7.10".equals(version); }

    static boolean reserved(String key) {
        return NATIVE_PHASE.equals(key) || NATIVE_DEATH.equals(key);
    }

    static boolean nativeDeath(String version) {
        return "1.18.2".equals(version) || "1.20.1".equals(version);
    }

    static String project(WorldObjects.Actor actor, String target, SnbtFields nativeTag) throws IOException {
        if (!VERSIONS.contains(actor.version) || !VERSIONS.contains(target)) throw new IOException("Unknown native dragon version");
        boolean phases = phaseEra(actor.version);
        if (phases != phaseEra(target)) throw new IOException("Native dragon movement models have no equivalent phase");
        SnbtFields state = actor.dragonState == null ? new SnbtFields() : SnbtFields.parse(actor.dragonState);
        if (actor.dragonState != null && !state.has(DEATH_TICKS)) throw new IOException("Dragon runtime record lacks its death cursor");
        for (String key : Arrays.asList(FIGHT_BOUND, FIGHT_ATTACHED)) {
            if (state.has(key) && (!state.raw(key).matches("[01][bB]") || !phases && state.integer(key, 0) != 0))
                throw new IOException("Invalid mounted End fight flag " + key);
        }
        if (!phases && (state.has(PHASE) || nativeTag.has(NATIVE_PHASE) || nativeTag.has(NATIVE_DEATH)))
            throw new IOException("The legacy dragon has no native phase or persisted death cursor");
        if (!nativeDeath(actor.version) && nativeTag.has(NATIVE_DEATH))
            throw new IOException("Unexpected native dragon death field");

        Integer phaseOnDisk = integer(nativeTag, NATIVE_PHASE, 0, HOVERING);
        Integer phaseLive = integer(state, PHASE, 0, HOVERING);
        if (phases && actor.dragonState != null && phaseLive == null)
            throw new IOException("Dragon runtime record lacks its phase");
        int phase = sameValue(phaseOnDisk, phaseLive, HOVERING, "dragon phase");

        Integer deathOnDisk = integer(nativeTag, NATIVE_DEATH, 0, DEATH_END - 1);
        Integer deathLive = integer(state, DEATH_TICKS, 0, DEATH_END - 1);
        boolean zeroHealth = nonPositiveHealth(nativeTag);
        if (deathOnDisk == null && deathLive == null && zeroHealth)
            throw new IOException("Dying dragon has no verified dedicated death cursor");
        int death = sameValue(deathOnDisk, deathLive, 0, "dragon death cursor");

        if (phases) {
            nativeTag.number(NATIVE_PHASE, phase);
            state.number(PHASE, phase);
        }
        if (nativeDeath(target)) nativeTag.number(NATIVE_DEATH, death);
        else nativeTag.remove(NATIVE_DEATH);
        state.number(DEATH_TICKS, death);
        return state.toString();
    }

    private static Integer integer(SnbtFields tag, String key, int min, int max) throws IOException {
        if (!tag.has(key)) return null;
        String raw = tag.raw(key);
        if (!raw.matches("[-+]?(?:0|[1-9][0-9]*)")) throw new IOException("Invalid native typed field " + key);
        int value = tag.integer(key, min);
        if (value < min || value > max) throw new IOException("Out-of-range native field " + key);
        return value;
    }

    private static int sameValue(Integer disk, Integer live, int fallback, String field) throws IOException {
        if (disk != null && live != null && !disk.equals(live)) throw new IOException("Conflicting native " + field);
        if (live != null) return live;
        return disk == null ? fallback : disk;
    }

    private static boolean nonPositiveHealth(SnbtFields tag) throws IOException {
        String key = tag.has("HealF") ? "HealF" : "Health";
        if (!tag.has(key)) throw new IOException("Dragon native health is unavailable");
        String raw = tag.raw(key).replaceFirst("[bBsSlLfFdD]$", "");
        try {
            float health = Float.parseFloat(raw);
            if (Float.isFinite(health)) return health <= 0;
        } catch (NumberFormatException bad) {
            throw new IOException("Invalid dragon health", bad);
        }
        throw new IOException("Invalid dragon health");
    }
}
