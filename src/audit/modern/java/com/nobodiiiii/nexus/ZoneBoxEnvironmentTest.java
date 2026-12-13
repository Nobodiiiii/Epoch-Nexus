package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import net.minecraft.client.resources.sounds.AbstractSoundInstance;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.storage.PrimaryLevelData;

import java.util.List;
import java.util.UUID;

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
        var update = ZoneBoxEnvironment.read(ZoneBoxEnvironment.capture(main).json());
        update.apply(guest);
        check(guest.getDayTime() == main.getDayTime() && guest.getGameTime() == 320, "日历同步不得改写时区的计划刻时钟");
        check(guest.getRainLevel(1) == .5f && guest.getThunderLevel(1) == .375f
            && guest.getLevelData().isRaining() && guest.getLevelData().isThundering()
            && ((PrimaryLevelData) guest.getLevelData()).getThunderTime() == 456, "雷暴强度、开关和计时保持一致");
        check(ZoneBoxEnvironment.flags(guest.getGameRules()) == ZoneBoxEnvironment.flags(rules)
            && guest.getGameRules().getInt(GameRules.RULE_RANDOMTICKING) == 0
            && guest.getGameRules().getInt(GameRules.RULE_SPAWN_RADIUS) == 42, "只覆盖共享规则");
        main.setDayTime(1000);
        rules.getRule(GameRules.RULE_DAYLIGHT).set(true, null);
        weather.setRaining(false);
        weather.setThundering(false);
        weather.setClearWeatherTime(100);
        main.setRainLevel(0);
        ZoneBoxEnvironment.capture(main).apply(guest);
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

    private static void verifySound() throws ReflectiveOperationException {
        var boxes = ZoneBounds.union(List.of(ZoneBounds.blockBox(-1, 64, 0, 2, 65, 2), ZoneBounds.blockBox(-1, 70, 0, 2, 71, 2)));
        var layout = new ZoneFrameWire.RenderLayout(1, 1, 64, 64);
        var camera = new ZoneCameraMath.CameraFramePacket(1, new ZoneCameraMath.Vec3(-.5, 66, 1), 53, -15, 0,
            70, .1f, 512, 64, 64, 0, 2, 1, 1, boxes);
        var listener = new ClientAudio.ListenerCamera(camera);
        check(listener.isInitialized() && listener.getPosition().x == -.5 && listener.getPosition().y == 66
            && listener.getYRot() == 53 && listener.getXRot() == -15, "后台听音位置与朝向应取自共享相机");
        for (boolean inside : List.of(true, false)) {
            var main = new ZoneFrameWire.RenderFrame(layout, boxes, 2, false, !inside, inside ? camera : null);
            var guest = new ZoneFrameWire.RenderFrame(layout, boxes, 2, true, inside, inside ? null : camera);
            for (int y : new int[]{63, 64, 66, 70, 72}) {
                var sound = ZoneNativeSound.playback(new ZoneSoundEvent(UUID.randomUUID(), "example:machine.loop",
                    ZoneSoundEvent.Category.BLOCKS, 2, -.5, y, 1, .75f, 1.25f, true));
                set(AbstractSoundInstance.class, sound, "looping", true);
                boolean inBox = y == 64 || y == 70;
                check(ClientAudio.boxSound(main, sound) != inBox && ClientAudio.boxSound(guest, sound) == inBox,
                    "纵向分层、夹层和上表面各有唯一声源");
                set(AbstractSoundInstance.class, sound, "relative", true);
                check(ClientAudio.boxSound(main, sound) == !inside && ClientAudio.boxSound(guest, sound) == inside,
                    "相对音效仅由前台播放");
            }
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
