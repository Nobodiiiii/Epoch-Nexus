package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import net.minecraft.world.GameRules;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.WorldInfo;

/** Mirror the visible clock and shared rules. Scheduled ticks stay on each native world's monotonic clock. */
final class LegacyClimate {
    private static final String[] RULES = {"doDaylightCycle", "doWeatherCycle", "doFireTick", "mobGriefing",
        "doMobSpawning", "doMobLoot", "doTileDrops", "doEntityDrops", "keepInventory", "naturalRegeneration",
        "drowningDamage", "fallDamage", "fireDamage", "freezeDamage",
        "spectatorsGenerateChunks", "disableElytraMovementCheck", "doLimitedCrafting"};

    private LegacyClimate() {}

    static ZoneBoxEnvironment capture(WorldServer world) {
        GameRules rules = world.getGameRules();
        int flags = 0, supported = 0;
        for (int i = 0; Features.ENV_RULES && i < RULES.length; i++) {
            if (!rules.hasRule(RULES[i])) continue;
            supported |= 1 << i;
            if (LegacyBindings.rule(rules, RULES[i])) flags |= 1 << i;
        }
        WorldInfo info = world.getWorldInfo();
        float rain = Features.ENV_WEATHER ? world.getRainStrength(1) : 0;
        float thunder = rain == 0 ? 0 : Math.min(1, LegacyBindings.thunder(world) / rain);
        ZoneEnvironmentWire.Environment sky = new ZoneEnvironmentWire.Environment(world.getTotalWorldTime(),
            Features.ENV_TIME ? world.getWorldTime() : 0, rain, thunder,
            Features.ENV_WEATHER && info.isRaining(), Features.ENV_WEATHER && info.isThundering());
        return new ZoneBoxEnvironment(sky,
            Features.ENV_WEATHER ? info.getRainTime() : 0, Features.ENV_WEATHER ? info.getThunderTime() : 0,
            Features.ENV_WEATHER ? LegacyBindings.clearWeather(info) : 0,
            Features.ENV_DIFFICULTY ? LegacyBindings.difficulty(world) : 0, Features.ENV_DIFFICULTY && LegacyBindings.locked(world),
            Features.ENV_RULES ? LegacyBindings.randomTicks(rules) : 0, flags, supported,
            Features.ENV_DEFAULT_MODE ? info.getGameType().getID() : null,
            Features.ENV_RULES && rules.hasRule("maxEntityCramming") ? LegacyBindings.intRule(rules, "maxEntityCramming") : null,
            null, null);
    }

    private static void applyRules(GameRules rules, ZoneBoxEnvironment state) {
        for (int i = 0; i < RULES.length; i++) {
            if (!state.supports(i)) continue;
            boolean value = (state.flags() & (1 << i)) != 0;
            if (rules.hasRule(RULES[i]) && LegacyBindings.rule(rules, RULES[i]) != value)
                rules.setOrCreateGameRule(RULES[i], Boolean.toString(value));
        }
        if (rules.hasRule("randomTickSpeed") && LegacyBindings.randomTicks(rules) != state.randomTicks())
            rules.setOrCreateGameRule("randomTickSpeed", Integer.toString(state.randomTicks()));
        if (state.cramming() != null && rules.hasRule("maxEntityCramming") && LegacyBindings.intRule(rules, "maxEntityCramming") != state.cramming())
            rules.setOrCreateGameRule("maxEntityCramming", Integer.toString(state.cramming()));
    }

    static void apply(WorldServer world, ZoneBoxEnvironment state) {
        if (Features.ENV_RULES) applyRules(world.getGameRules(), state);
        if (Features.ENV_DIFFICULTY) LegacyBindings.difficulty(world, state.difficulty(), state.locked());
        ZoneEnvironmentWire.Environment sky = state.sky();
        WorldInfo info = world.getWorldInfo();
        if (Features.ENV_DEFAULT_MODE && state.defaultMode() != null && info.getGameType().getID() != state.defaultMode())
            LegacyBindings.defaultMode(info, state.defaultMode());
        boolean wasRaining = false;
        float oldRain = 0, oldThunder = 0;
        if (Features.ENV_WEATHER) {
            wasRaining = world.isRaining();
            oldRain = world.getRainStrength(1);
            oldThunder = oldRain == 0 ? 0 : Math.min(1, LegacyBindings.thunder(world) / oldRain);
            info.setRainTime(state.rainTime());
            info.setThunderTime(state.thunderTime());
            LegacyBindings.clearWeather(info, state.clearTime());
            info.setRaining(sky.raining);
            info.setThundering(sky.thundering);
        }
        if (Features.ENV_TIME) world.setWorldTime(sky.dayTime);
        if (Features.ENV_WEATHER) {
            world.setRainStrength(sky.rain);
            world.setThunderStrength(sky.thunder);
            LegacyBindings.syncWeather(world, wasRaining, oldRain, oldThunder, sky.rain, sky.thunder);
        }
    }
}
