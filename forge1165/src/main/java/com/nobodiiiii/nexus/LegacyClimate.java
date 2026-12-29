package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import net.minecraft.world.Difficulty;
import net.minecraft.world.GameRules;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.storage.IServerWorldInfo;
import java.util.Arrays;
import java.util.List;
import static net.minecraft.world.GameRules.*;

final class LegacyClimate {
    private static final List<RuleKey<BooleanValue>> RULES = Arrays.asList(RULE_DAYLIGHT, RULE_WEATHER_CYCLE,
        RULE_DOFIRETICK, RULE_MOBGRIEFING, RULE_DOMOBSPAWNING, RULE_DOMOBLOOT, RULE_DOBLOCKDROPS, RULE_DOENTITYDROPS,
        RULE_KEEPINVENTORY, RULE_NATURAL_REGENERATION, RULE_DROWNING_DAMAGE, RULE_FALL_DAMAGE, RULE_FIRE_DAMAGE);

    static ZoneBoxEnvironment capture(ServerWorld level) {
        GameRules rules = level.getGameRules();
        int flags = 1 << RULES.size();
        for (int i = 0; i < RULES.size(); i++) if (rules.getBoolean(RULES.get(i))) flags |= 1 << i;
        IServerWorldInfo info = (IServerWorldInfo) level.getLevelData();
        float rain = level.getRainLevel(1);
        ZoneEnvironmentWire.Environment sky = new ZoneEnvironmentWire.Environment(level.getGameTime(),level.getDayTime(),rain,
            rain == 0 ? 0 : Math.min(1,level.getThunderLevel(1)/rain),info.isRaining(),info.isThundering());
        return new ZoneBoxEnvironment(sky,info.getRainTime(),info.getThunderTime(),info.getClearWeatherTime(),
            level.getDifficulty().getId(),info.isDifficultyLocked(),rules.getInt(RULE_RANDOMTICKING),flags);
    }

    static void apply(ServerWorld level, ZoneBoxEnvironment state) {
        GameRules rules = level.getGameRules();
        for (int i = 0; i < RULES.size(); i++) {
            boolean value = (state.flags() & (1 << i)) != 0;
            if (rules.getBoolean(RULES.get(i)) != value) rules.getRule(RULES.get(i)).set(value,level.getServer());
        }
        if (rules.getInt(RULE_RANDOMTICKING) != state.randomTicks())
            rules.getRule(RULE_RANDOMTICKING).tryDeserialize(Integer.toString(state.randomTicks()));
        IServerWorldInfo info = (IServerWorldInfo)level.getLevelData();
        if (level.getDifficulty().getId() != state.difficulty()) level.getServer().setDifficulty(Difficulty.byId(state.difficulty()),true);
        if (info.isDifficultyLocked() != state.locked()) level.getServer().setDifficultyLocked(state.locked());
        ZoneEnvironmentWire.Environment sky = state.sky();
        level.setDayTime(sky.dayTime);
        level.setWeatherParameters(state.clearTime(),state.rainTime(),sky.raining,sky.thundering);
        info.setThunderTime(state.thunderTime());
        level.setRainLevel(sky.rain);
        level.setThunderLevel(sky.thunder);
    }
}
