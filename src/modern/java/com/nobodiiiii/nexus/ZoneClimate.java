package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.storage.ServerLevelData;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Synchronizes only the shared visual clock and weather; the native simulation keeps its own game ticks. */
final class ZoneClimate {
    static final boolean ENABLED = Features.ENV_TIME || Features.ENV_WEATHER;
    private final ServerLevel level;
    private final boolean special, daylightRule, weatherRule;
    private final ZoneViewChannel channel;
    private final AtomicBoolean inFlight = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Epoch Nexus zone environment");
        thread.setDaemon(true);
        return thread;
    });
    private volatile ZoneEnvironmentWire.Environment sample;
    private volatile String error = "";
    private long broadcast = -1;

    ZoneClimate(ServerLevel level, boolean special, ZoneViewChannel channel) {
        this.level = level;
        this.special = special;
        this.channel = channel;
        daylightRule = Features.ENV_TIME && level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT);
        weatherRule = Features.ENV_WEATHER && level.getGameRules().getBoolean(GameRules.RULE_WEATHER_CYCLE);
        if (special) rules(false, false);
    }

    void tick() {
        if (!special) sample = capture(level);
        else {
            var current = sample;
            if (current != null) {
                boolean send = current.sample > broadcast && !level.players().isEmpty();
                apply(level, current, send, send);
                if (send) broadcast = current.sample;
            }
        }
        if (inFlight.compareAndSet(false, true)) worker.execute(this::exchange);
        Nexus.bridge().diagnostics.put("zoneClimateError", error);
    }

    static ZoneEnvironmentWire.Environment capture(ServerLevel level) {
        long dayTime = Features.ENV_TIME ? level.getDayTime() : 0;
        if (!Features.ENV_WEATHER)
            return new ZoneEnvironmentWire.Environment(level.getGameTime(), dayTime, 0, 0, false, false);
        float rain = level.getRainLevel(1);
        // Vanilla's getter multiplies thunder by rain for rendering.
        float thunder = rain == 0 ? 0 : Math.min(level.getThunderLevel(1) / rain, 1);
        ServerLevelData data = (ServerLevelData) level.getLevelData();
        return new ZoneEnvironmentWire.Environment(level.getGameTime(), dayTime, rain, thunder, data.isRaining(), data.isThundering());
    }

    private void exchange() {
        try {
            if (special) {
                var previous = sample;
                var next = channel.environmentAfter(previous == null ? -1 : previous.sample);
                if (next != null) sample = next;
            } else channel.publish(sample);
            error = "";
        } catch (IOException | RuntimeException failure) {
            error = failure.toString();
        } finally { inFlight.set(false); }
    }

    static void apply(ServerLevel level, ZoneEnvironmentWire.Environment weather, boolean sendTime, boolean sendWeather) {
        sendTime &= Features.ENV_TIME;
        sendWeather &= Features.ENV_WEATHER;
        if (Features.ENV_TIME) level.setDayTime(weather.dayTime);
        boolean rainChanged = false;
        if (Features.ENV_WEATHER) {
            ServerLevelData data = (ServerLevelData) level.getLevelData();
            rainChanged = data.isRaining() != weather.raining;
            data.setRaining(weather.raining);
            data.setThundering(weather.thundering);
            level.setRainLevel(weather.rain);
            level.setThunderLevel(weather.thunder);
        }
        if (!sendTime && !sendWeather && !rainChanged) return;
        for (var observer : level.players()) {
            if (sendTime) observer.connection.send(new ClientboundSetTimePacket(level.getGameTime(), weather.dayTime,
                level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT)));
            if (rainChanged) observer.connection.send(new ClientboundGameEventPacket(weather.raining
                ? ClientboundGameEventPacket.START_RAINING : ClientboundGameEventPacket.STOP_RAINING, 0));
            if (sendWeather || rainChanged) {
                observer.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.RAIN_LEVEL_CHANGE, weather.rain));
                observer.connection.send(new ClientboundGameEventPacket(ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE, weather.thunder));
            }
        }
    }

    private void rules(boolean daylight, boolean weather) {
        if (Features.ENV_TIME) level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(daylight, level.getServer());
        if (Features.ENV_WEATHER) level.getGameRules().getRule(GameRules.RULE_WEATHER_CYCLE).set(weather, level.getServer());
    }

    void stop(boolean restoreRules) {
        worker.shutdownNow();
        if (restoreRules && special) rules(daylightRule, weatherRule);
    }
}
