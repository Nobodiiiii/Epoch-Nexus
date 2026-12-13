package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A single observation of the stock End fight. Nullable fields retain native absence. */
public final class DragonFightState {
    public static final String DIMENSION = "minecraft:the_end";
    public static final int MAX_CRYSTALS = 64;

    public boolean needsStateScanning, dragonKilled, previouslyKilled;
    public String dragonId;
    public int[] exitPortal, gateways;
    public Respawn respawn;

    public static final class Crystal {
        public String id;
        public int[] position;
    }

    public static final class Respawn {
        public String phase;
        public int ticks;
        /** Native iteration order, or absent when an older save records no attached crystals. */
        public List<Crystal> crystals;
    }

    public void validate() throws IOException {
        if (dragonId != null) requireUuid(dragonId);
        if (exitPortal != null) requirePosition(exitPortal);
        if (gateways != null) {
            if (gateways.length > 20) throw new IOException("Too many End gateway indices");
            int seen = 0;
            for (int gateway : gateways) {
                if (gateway < 0 || gateway >= 20 || (seen & (1 << gateway)) != 0)
                    throw new IOException("Invalid or repeated End gateway index");
                seen |= 1 << gateway;
            }
        }
        if (respawn == null) return;
        if (respawn.phase == null) throw new IOException("Missing End dragon respawn phase");
        int lastTick;
        switch (respawn.phase) {
            case "START": lastTick = 0; break;
            case "PREPARING_TO_SUMMON_PILLARS":
            case "SUMMONING_DRAGON": lastTick = 100; break;
            case "SUMMONING_PILLARS": lastTick = 400; break;
            default: throw new IOException("Unknown End dragon respawn phase");
        }
        if (respawn.ticks < 0 || respawn.ticks > lastTick) throw new IOException("Invalid End dragon respawn tick");
        if (respawn.crystals == null) return;
        if (respawn.crystals.size() > MAX_CRYSTALS) throw new IOException("Too many attached End crystals");
        for (Crystal crystal : respawn.crystals) {
            if (crystal == null) throw new IOException("Missing attached End crystal");
            requireUuid(crystal.id);
            requirePosition(crystal.position);
        }
    }

    public DragonFightState copy() {
        DragonFightState result = new DragonFightState();
        result.needsStateScanning = needsStateScanning;
        result.dragonKilled = dragonKilled;
        result.previouslyKilled = previouslyKilled;
        result.dragonId = dragonId;
        result.exitPortal = exitPortal == null ? null : exitPortal.clone();
        result.gateways = gateways == null ? null : gateways.clone();
        if (respawn != null) {
            result.respawn = new Respawn();
            result.respawn.phase = respawn.phase;
            result.respawn.ticks = respawn.ticks;
            if (respawn.crystals != null) {
                result.respawn.crystals = new ArrayList<>(respawn.crystals.size());
                for (Crystal crystal : respawn.crystals) {
                    Crystal copy = new Crystal();
                    copy.id = crystal.id;
                    copy.position = crystal.position.clone();
                    result.respawn.crystals.add(copy);
                }
            }
        }
        return result;
    }

    private static void requireUuid(String value) throws IOException {
        try {
            if (value != null && UUID.fromString(value).toString().equals(value)) return;
        } catch (IllegalArgumentException bad) {
            throw new IOException("Invalid End fight UUID", bad);
        }
        throw new IOException("Invalid End fight UUID");
    }

    private static void requirePosition(int[] position) throws IOException {
        if (position == null || position.length != 3) throw new IOException("Invalid End fight block position");
    }
}
