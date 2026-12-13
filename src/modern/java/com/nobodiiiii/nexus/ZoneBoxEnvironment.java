package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.storage.ServerLevelData;

import java.util.List;

/** The main save owns global settings even while the player is in the guest world. */
record ZoneBoxEnvironment(ZoneFrameWire.Environment sky, int rainTime, int thunderTime, int clearTime,
                          int difficulty, boolean locked, int randomTicks, int flags) {
    // Bit order is part of the wire format. Only include keys with the same meaning on both versions.
    private static final List<GameRules.Key<GameRules.BooleanValue>> RULES = List.of(
        GameRules.RULE_DAYLIGHT, GameRules.RULE_WEATHER_CYCLE, GameRules.RULE_DOFIRETICK,
        GameRules.RULE_MOBGRIEFING, GameRules.RULE_DOMOBSPAWNING, GameRules.RULE_DOMOBLOOT,
        GameRules.RULE_DOBLOCKDROPS, GameRules.RULE_DOENTITYDROPS, GameRules.RULE_KEEPINVENTORY,
        GameRules.RULE_NATURAL_REGENERATION, GameRules.RULE_DROWNING_DAMAGE, GameRules.RULE_FALL_DAMAGE,
        GameRules.RULE_FIRE_DAMAGE, GameRules.RULE_FREEZE_DAMAGE);

    ZoneBoxEnvironment {
        if (difficulty < 0 || difficulty > 3 || flags >>> RULES.size() != 0)
            throw new IllegalArgumentException("Invalid zone world settings");
    }

    static ZoneBoxEnvironment capture(ServerLevel level) {
        var data = (ServerLevelData) level.getLevelData();
        var rules = level.getGameRules();
        return new ZoneBoxEnvironment(ZoneClimate.capture(level), data.getRainTime(), data.getThunderTime(),
            data.getClearWeatherTime(), data.getDifficulty().getId(), data.isDifficultyLocked(),
            rules.getInt(GameRules.RULE_RANDOMTICKING), flags(rules));
    }

    static int flags(GameRules rules) {
        int result = 0;
        for (int i = 0; i < RULES.size(); i++) if (rules.getBoolean(RULES.get(i))) result |= 1 << i;
        return result;
    }

    private void applyRules(GameRules rules, MinecraftServer server) {
        for (int i = 0; i < RULES.size(); i++) {
            var rule = rules.getRule(RULES.get(i));
            boolean value = (flags & (1 << i)) != 0;
            if (rule.get() != value) rule.set(value, server);
        }
        var speed = rules.getRule(GameRules.RULE_RANDOMTICKING);
        if (speed.get() != randomTicks) speed.set(randomTicks, server);
    }

    void apply(ServerLevel level) {
        var server = level.getServer();
        var data = (ServerLevelData) level.getLevelData();
        var rules = level.getGameRules();
        boolean daylight = rules.getBoolean(GameRules.RULE_DAYLIGHT);
        applyRules(rules, server);
        if (data.getDifficulty().getId() != difficulty) server.setDifficulty(Difficulty.byId(difficulty), true);
        if (data.isDifficultyLocked() != locked) server.setDifficultyLocked(locked);
        data.setRainTime(rainTime);
        data.setThunderTime(thunderTime);
        data.setClearWeatherTime(clearTime);
        // Leave the local game tick and all deadlines based on it untouched.
        boolean clockChanged = level.getDayTime() != sky.dayTime || daylight != rules.getBoolean(GameRules.RULE_DAYLIGHT);
        boolean weatherChanged = level.getRainLevel(1) != sky.rain || data.isThundering() != sky.thundering
            || Math.abs(level.getThunderLevel(1) - sky.rain * sky.thunder) > 1e-5f;
        ZoneClimate.apply(level, sky, clockChanged, weatherChanged);
    }

    JsonObject json() {
        var out = sky.json();
        out.addProperty("rainTime", rainTime);
        out.addProperty("thunderTime", thunderTime);
        out.addProperty("clearTime", clearTime);
        out.addProperty("difficulty", difficulty);
        out.addProperty("locked", locked);
        out.addProperty("randomTicks", randomTicks);
        out.addProperty("flags", flags);
        return out;
    }

    static ZoneBoxEnvironment read(JsonObject data) {
        return new ZoneBoxEnvironment(ZoneFrameWire.Environment.read(data), data.get("rainTime").getAsInt(),
            data.get("thunderTime").getAsInt(), data.get("clearTime").getAsInt(), data.get("difficulty").getAsInt(),
            data.get("locked").getAsBoolean(), data.get("randomTicks").getAsInt(), data.get("flags").getAsInt());
    }
}
