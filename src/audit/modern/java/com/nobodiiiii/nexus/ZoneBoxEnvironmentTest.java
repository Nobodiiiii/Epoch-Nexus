package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.storage.PrimaryLevelData;

import java.util.List;

final class ZoneBoxEnvironmentTest {
    static void run() throws ReflectiveOperationException {
        var main = world(700_000);
        var guest = world(320);
        var weather = (PrimaryLevelData) main.getLevelData();
        main.setDayTime(9 * 24000L + 18000);
        weather.setRaining(true);
        weather.setThundering(true);
        weather.setRainTime(123);
        weather.setThunderTime(456);
        main.setRainLevel(.5f);
        main.setThunderLevel(.75f);
        var rules = main.getGameRules();
        rules.getRule(GameRules.RULE_DAYLIGHT).set(false, null);
        rules.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, null);
        rules.getRule(GameRules.RULE_RANDOMTICKING).set(0, null);
        rules.getRule(GameRules.RULE_KEEPINVENTORY).set(true, null);
        guest.getGameRules().getRule(GameRules.RULE_SPAWN_RADIUS).set(42, null);
        var update = ZoneBoxEnvironment.read(NativeEnvironment.capture(main).json());
        NativeEnvironment.apply(guest, update);
        check(guest.getDayTime() == main.getDayTime() && guest.getGameTime() == 320, "日历同步不得改写时区的计划刻时钟");
        check(guest.getRainLevel(1) == .5f && guest.getThunderLevel(1) == .375f
            && guest.getLevelData().isRaining() && guest.getLevelData().isThundering()
            && ((PrimaryLevelData) guest.getLevelData()).getThunderTime() == 456, "雷暴强度、开关和计时保持一致");
        check(NativeEnvironment.flags(guest.getGameRules()) == NativeEnvironment.flags(rules)
            && guest.getGameRules().getInt(GameRules.RULE_RANDOMTICKING) == 0
            && guest.getGameRules().getInt(GameRules.RULE_SPAWN_RADIUS) == 42, "只覆盖共享规则");
        main.setDayTime(1000);
        rules.getRule(GameRules.RULE_DAYLIGHT).set(true, null);
        weather.setRaining(false);
        weather.setThundering(false);
        weather.setClearWeatherTime(100);
        main.setRainLevel(0);
        NativeEnvironment.apply(guest, NativeEnvironment.capture(main));
        check(guest.getDayTime() == 1000 && guest.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT)
            && !guest.getLevelData().isRaining() && !guest.getLevelData().isThundering()
            && ((PrimaryLevelData) guest.getLevelData()).getClearWeatherTime() == 100, "主端回拨时间、恢复昼夜和放晴");
        verifySound();
        System.out.println("PASS 方块盒昼夜、雷雨、通用规则、本地计划刻隔离和三维音效归属");
    }

    private static ServerLevel world(long time) throws ReflectiveOperationException {
        var level = NativeProjectileTest.allocate(ServerLevel.class);
        var data = NativeProjectileTest.allocate(PrimaryLevelData.class);
        set(PrimaryLevelData.class, data, "settings",
            new LevelSettings("box", GameType.SURVIVAL, false, Difficulty.HARD, false, new GameRules(), null));
        data.setGameTime(time);
        set(Level.class, level, "levelData", data);
        set(ServerLevel.class, level, "serverLevelData", data);
        set(ServerLevel.class, level, "players", List.of());
        return level;
    }

    private static void verifySound() {
        var boxes = ZoneBounds.union(List.of(ZoneBounds.blockBox(-1, 64, 0, 2, 65, 2), ZoneBounds.blockBox(-1, 70, 0, 2, 71, 2)));
        var camera = new ZoneCameraMath.CameraFramePacket(1, new ZoneCameraMath.Vec3(-.5, 66, 1), 53, -15, 0,
            70, .1f, 512, 64, 64, 0, 2, 1, 1, boxes);
        var listener = new ClientAudio.ListenerCamera(camera);
        check(listener.isInitialized() && listener.getPosition().x == -.5 && listener.getPosition().y == 66
            && listener.getYRot() == 53 && listener.getXRot() == -15, "后台听音位置与朝向应取自共享相机");
        for (SoundSource source : SoundSource.values()) {
            boolean background = source == SoundSource.MUSIC || source == SoundSource.WEATHER || source == SoundSource.AMBIENT;
            check(ClientAudio.allow(false, true, false, source), "主实例保留全部原生音效和固定背景音: " + source);
            check(!ClientAudio.allow(false, true, true, source), "对端暂停时观察端屏蔽新音效: " + source);
            check(!ClientAudio.allow(true, false, false, source), "待机客端屏蔽全部音效: " + source);
            check(ClientAudio.allow(true, true, false, source) == !background, "活跃客端只屏蔽背景音其余原生直出: " + source);
            check(!ClientAudio.allow(true, true, true, source), "对端暂停时客端屏蔽新音效: " + source);
        }
    }

    private static void set(Class<?> type, Object instance, String name, Object value) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
