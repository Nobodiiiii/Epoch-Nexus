package com.nobodiiiii.nexus;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.ServerLevelData;

import java.util.List;

final class NativeEnvironment {
    private NativeEnvironment() {}

    // Bit order is part of the wire format. Only include keys with the same meaning on both versions.
    private static final List<GameRules.Key<GameRules.BooleanValue>> RULES = new java.util.ArrayList<>(List.of(
        GameRules.RULE_DAYLIGHT, GameRules.RULE_WEATHER_CYCLE, GameRules.RULE_DOFIRETICK,
        GameRules.RULE_MOBGRIEFING, GameRules.RULE_DOMOBSPAWNING, GameRules.RULE_DOMOBLOOT,
        GameRules.RULE_DOBLOCKDROPS, GameRules.RULE_DOENTITYDROPS, GameRules.RULE_KEEPINVENTORY,
        GameRules.RULE_NATURAL_REGENERATION, GameRules.RULE_DROWNING_DAMAGE, GameRules.RULE_FALL_DAMAGE,
        GameRules.RULE_FIRE_DAMAGE, GameRules.RULE_FREEZE_DAMAGE,
        GameRules.RULE_SPECTATORSGENERATECHUNKS, GameRules.RULE_DISABLE_ELYTRA_MOVEMENT_CHECK,
        GameRules.RULE_LIMITED_CRAFTING, GameRules.RULE_DISABLE_RAIDS, GameRules.RULE_DOINSOMNIA,
        GameRules.RULE_DO_IMMEDIATE_RESPAWN, GameRules.RULE_DO_PATROL_SPAWNING, GameRules.RULE_DO_TRADER_SPAWNING));
    private static final int SUPPORTED;
    static {
        // Keep holes for rules unavailable on an older engine so following bits stay aligned.
        RULES.addAll(ForgeWorldAdapter.LATER_RULES);
        int mask = 0;
        for (int i = 0; i < RULES.size(); i++) if (RULES.get(i) != null) mask |= 1 << i;
        SUPPORTED = mask;
    }

    static ZoneBoxEnvironment capture(ServerLevel level) {
        var data = (ServerLevelData) level.getLevelData();
        var rules = level.getGameRules();
        return new ZoneBoxEnvironment(ZoneClimate.capture(level),
            Features.ENV_WEATHER ? data.getRainTime() : 0, Features.ENV_WEATHER ? data.getThunderTime() : 0,
            Features.ENV_WEATHER ? data.getClearWeatherTime() : 0,
            Features.ENV_DIFFICULTY ? data.getDifficulty().getId() : 0, Features.ENV_DIFFICULTY && data.isDifficultyLocked(),
            Features.ENV_RULES ? rules.getInt(GameRules.RULE_RANDOMTICKING) : 0,
            Features.ENV_RULES ? flags(rules) : 0, Features.ENV_RULES ? SUPPORTED : 0,
            Features.ENV_DEFAULT_MODE ? data.getGameType().getId() : null,
            Features.ENV_RULES ? rules.getInt(GameRules.RULE_MAX_ENTITY_CRAMMING) : null,
            Features.ENV_RULES ? rules.getInt(GameRules.RULE_PLAYERS_SLEEPING_PERCENTAGE) : null,
            Features.ENV_RULES && ForgeWorldAdapter.SNOW_HEIGHT != null ? rules.getInt(ForgeWorldAdapter.SNOW_HEIGHT) : null);
    }

    static int flags(GameRules rules) {
        int result = 0;
        for (int i = 0; i < RULES.size(); i++) if (RULES.get(i) != null && rules.getBoolean(RULES.get(i))) result |= 1 << i;
        return result;
    }

    private static void applyRules(ZoneBoxEnvironment env, GameRules rules, MinecraftServer server) {
        for (int i = 0; i < RULES.size(); i++) {
            if (RULES.get(i) == null || !env.supports(i)) continue;
            var rule = rules.getRule(RULES.get(i));
            boolean value = (env.flags() & (1 << i)) != 0;
            if (rule.get() != value) rule.set(value, server);
        }
        applyInt(rules, server, GameRules.RULE_RANDOMTICKING, env.randomTicks());
        applyInt(rules, server, GameRules.RULE_MAX_ENTITY_CRAMMING, env.cramming());
        applyInt(rules, server, GameRules.RULE_PLAYERS_SLEEPING_PERCENTAGE, env.sleeping());
        if (ForgeWorldAdapter.SNOW_HEIGHT != null) applyInt(rules, server, ForgeWorldAdapter.SNOW_HEIGHT, env.snowHeight());
    }

    private static void applyInt(GameRules rules, MinecraftServer server, GameRules.Key<GameRules.IntegerValue> key, Integer value) {
        if (value != null && rules.getInt(key) != value) rules.getRule(key).set(value, server);
    }

    static void apply(ServerLevel level, ZoneBoxEnvironment env) {
        var server = level.getServer();
        var data = (ServerLevelData) level.getLevelData();
        var rules = level.getGameRules();
        boolean daylight = Features.ENV_TIME && rules.getBoolean(GameRules.RULE_DAYLIGHT);
        if (Features.ENV_RULES) applyRules(env, rules, server);
        // The world's default does not change the current player's mode or the observer's role.
        if (Features.ENV_DEFAULT_MODE && env.defaultMode() != null && data.getGameType().getId() != env.defaultMode())
            data.setGameType(GameType.byId(env.defaultMode()));
        if (Features.ENV_DIFFICULTY) {
            if (data.getDifficulty().getId() != env.difficulty()) server.setDifficulty(Difficulty.byId(env.difficulty()), true);
            if (data.isDifficultyLocked() != env.locked()) server.setDifficultyLocked(env.locked());
        }
        if (Features.ENV_WEATHER) {
            data.setRainTime(env.rainTime());
            data.setThunderTime(env.thunderTime());
            data.setClearWeatherTime(env.clearTime());
        }
        // Leave the local game tick and all deadlines based on it untouched.
        boolean clockChanged = Features.ENV_TIME && (level.getDayTime() != env.sky().dayTime || daylight != rules.getBoolean(GameRules.RULE_DAYLIGHT));
        boolean weatherChanged = Features.ENV_WEATHER && (level.getRainLevel(1) != env.sky().rain || data.isThundering() != env.sky().thundering
            || Math.abs(level.getThunderLevel(1) - env.sky().rain * env.sky().thunder) > 1e-5f);
        ZoneClimate.apply(level, env.sky(), clockChanged, weatherChanged);
    }

}
