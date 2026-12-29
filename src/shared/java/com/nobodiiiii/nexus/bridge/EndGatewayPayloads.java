package com.nobodiiiii.nexus.bridge;

/** Canonical gateway identity and remaining loaded server ticks of its live cooldown. */
public final class EndGatewayPayloads {
    public static final String ID = "minecraft:end_gateway";
    public static final String COOLDOWN = "NexusEndGatewayCooldown";
    public static final int MAX_COOLDOWN = 100;

    private EndGatewayPayloads() {}

    public static boolean supported(String version) {
        return GameVersion.supports(version, GameVersion.Feature.END_GATEWAY);
    }
}
