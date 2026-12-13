package com.nobodiiiii.nexus.bridge;

/** Canonical gateway identity and remaining loaded server ticks of its live cooldown. */
public final class EndGatewayPayloads {
    public static final String ID = "minecraft:end_gateway";
    public static final String COOLDOWN = "NexusEndGatewayCooldown";
    public static final int MAX_COOLDOWN = 100;

    private EndGatewayPayloads() {}

    public static boolean supported(String version) {
        return "1.12.2".equals(version) || "1.16.5".equals(version)
                || "1.18.2".equals(version) || "1.20.1".equals(version);
    }
}
