package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;

/** Shared native settings. An absent rule must not overwrite the other world's value. */
record ZoneBoxEnvironment(ZoneEnvironmentWire.Environment sky, int rainTime, int thunderTime, int clearTime,
                          int difficulty, boolean locked, int randomTicks, int flags, int supported,
                          Integer defaultMode, Integer cramming, Integer sleeping, Integer snowHeight) {
    ZoneBoxEnvironment(ZoneEnvironmentWire.Environment sky, int rainTime, int thunderTime, int clearTime,
                       int difficulty, boolean locked, int randomTicks, int flags) {
        this(sky, rainTime, thunderTime, clearTime, difficulty, locked, randomTicks, flags, (1 << 14) - 1,
            null, null, null, null);
    }

    ZoneBoxEnvironment {
        if (difficulty < 0 || difficulty > 3 || (flags & ~supported) != 0
                || defaultMode != null && (defaultMode < 0 || defaultMode > 3))
            throw new IllegalArgumentException("Invalid zone world settings");
    }

    boolean supports(int bit) { return (supported & 1 << bit) != 0; }

    JsonObject json() {
        var out = sky.json();
        if (Features.ENV_WEATHER) {
            out.addProperty("rainTime", rainTime);
            out.addProperty("thunderTime", thunderTime);
            out.addProperty("clearTime", clearTime);
        }
        if (Features.ENV_DIFFICULTY) {
            out.addProperty("difficulty", difficulty);
            out.addProperty("locked", locked);
        }
        if (Features.ENV_DEFAULT_MODE && defaultMode != null) out.addProperty("defaultMode", defaultMode);
        if (Features.ENV_RULES) {
            out.addProperty("randomTicks", randomTicks);
            out.addProperty("flags", flags);
            out.addProperty("supported", supported);
            if (cramming != null) out.addProperty("cramming", cramming);
            if (sleeping != null) out.addProperty("sleeping", sleeping);
            if (snowHeight != null) out.addProperty("snowHeight", snowHeight);
        }
        return out;
    }

    static ZoneBoxEnvironment read(JsonObject data) {
        return new ZoneBoxEnvironment(ZoneEnvironmentWire.Environment.read(data),
            Features.ENV_WEATHER ? data.get("rainTime").getAsInt() : 0,
            Features.ENV_WEATHER ? data.get("thunderTime").getAsInt() : 0,
            Features.ENV_WEATHER ? data.get("clearTime").getAsInt() : 0,
            Features.ENV_DIFFICULTY ? data.get("difficulty").getAsInt() : 0,
            Features.ENV_DIFFICULTY && data.get("locked").getAsBoolean(),
            Features.ENV_RULES ? data.get("randomTicks").getAsInt() : 0,
            Features.ENV_RULES ? data.get("flags").getAsInt() : 0,
            Features.ENV_RULES ? data.get("supported").getAsInt() : 0,
            setting(data,"defaultMode"), setting(data,"cramming"), setting(data,"sleeping"), setting(data,"snowHeight"));
    }

    private static Integer setting(JsonObject data, String key) {
        return data.has(key) ? data.get(key).getAsBigDecimal().intValueExact() : null;
    }
}
