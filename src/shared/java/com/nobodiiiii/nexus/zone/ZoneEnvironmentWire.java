package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.Features;

/** Low-frequency world clock/weather relay protocol operations (rendering-independent). */
public final class ZoneEnvironmentWire {
    public static boolean relayed(String operation) {
        switch (operation) {
            case "zonePostEnvironment": case "zoneReadEnvironment": return true;
            default: return false;
        }
    }

    public static final class Environment {
        public final long sample, dayTime;
        public final float rain, thunder;
        public final boolean raining, thundering;

        public Environment(long sample, long dayTime, float rain, float thunder, boolean raining, boolean thundering) {
            if (sample < 0 || !(rain >= 0 && rain <= 1) || !(thunder >= 0 && thunder <= 1))
                throw new IllegalArgumentException("Invalid zone environment sample");
            this.sample = sample;
            this.dayTime = dayTime;
            this.rain = rain;
            this.thunder = thunder;
            this.raining = raining;
            this.thundering = thundering;
        }

        public JsonObject json() {
            JsonObject out = new JsonObject();
            out.addProperty("sample", sample);
            if (Features.ENV_TIME) out.addProperty("dayTime", dayTime);
            if (Features.ENV_WEATHER) {
                out.addProperty("rain", rain);
                out.addProperty("thunder", thunder);
                out.addProperty("raining", raining);
                out.addProperty("thundering", thundering);
            }
            return out;
        }

        public static Environment read(JsonObject data) {
            long sample = longInteger(data, "sample");
            long dayTime = Features.ENV_TIME ? longInteger(data, "dayTime") : 0;
            if (!Features.ENV_WEATHER) return new Environment(sample, dayTime, 0, 0, false, false);
            return new Environment(sample, dayTime, data.get("rain").getAsFloat(), data.get("thunder").getAsFloat(),
                data.get("raining").getAsBoolean(), data.get("thundering").getAsBoolean());
        }
    }

    private static long longInteger(JsonObject data, String key) {
        if (!data.has(key) || !data.get(key).isJsonPrimitive() || !data.getAsJsonPrimitive(key).isNumber())
            throw new IllegalArgumentException("Invalid zone environment integer " + key);
        return data.get(key).getAsBigDecimal().longValueExact();
    }

    private ZoneEnvironmentWire() {}
}
