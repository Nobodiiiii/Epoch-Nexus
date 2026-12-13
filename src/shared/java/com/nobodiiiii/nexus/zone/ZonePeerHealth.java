package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonElement;

/** The native tick timestamp is telemetry. Relay presence and lifecycle govern disconnection. */
public final class ZonePeerHealth {
    private ZonePeerHealth() {}

    public static String failure(boolean leaseAlive, boolean nativeExpected, JsonElement status) {
        if (!leaseAlive) return "时区中继租约已失联";
        if (!nativeExpected || status == null || !status.isJsonObject()) return "";
        var report = status.getAsJsonObject();
        var lifecycle = report.get("zoneLifecycle");
        if (lifecycle == null || !lifecycle.isJsonPrimitive()) return "";
        return switch (lifecycle.getAsString()) {
            case "CLOSING", "STANDBY" -> report.has("zoneFailure") && report.get("zoneFailure").isJsonPrimitive()
                ? report.get("zoneFailure").getAsString() : "时区原生服务端正在关闭或已退出";
            default -> "";
        };
    }
}
