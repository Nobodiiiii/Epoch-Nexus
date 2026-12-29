package com.nobodiiiii.nexus;

import com.mojang.authlib.GameProfile;
import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.TextFilter;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;
import net.minecraft.world.phys.Vec3;

/** Supplies the actual native player and packet logic with detached services. */
final class PearlPlayerFixturePlatform {
    static ServerPlayer player(EndDragonFightFixtureLevel level, UUID uuid, List<Vec3> packets) throws Exception {
        TestServer server = NativeProjectileTest.allocate(TestServer.class);
        TestPlayers players = NativeProjectileTest.allocate(TestPlayers.class);
        players.players = new ArrayList<>();
        Field nativePlayers = net.minecraft.server.players.PlayerList.class.getDeclaredField("players");
        nativePlayers.setAccessible(true);
        nativePlayers.set(players, players.players);
        players.stats = new ServerStatsCounter(server, new File("epoch-detached-pearl-stats-unused.json"));
        players.advancements = NativeProjectileTest.allocate(PlayerAdvancements.class);
        server.players = players;
        server.board = new ServerScoreboard(server);
        level.pearlFixtureServer = server;
        net.minecraft.world.damagesource.DamageSources damage = NativeProjectileTest.allocate(net.minecraft.world.damagesource.DamageSources.class);
        Field fall = net.minecraft.world.damagesource.DamageSources.class.getDeclaredField("fall");
        fall.setAccessible(true);
        fall.set(damage, new net.minecraft.world.damagesource.DamageSource(net.minecraft.core.Holder.direct(new net.minecraft.world.damagesource.DamageType("fall", 0.0F))));
        Field sources = net.minecraft.world.level.Level.class.getDeclaredField("damageSources");
        sources.setAccessible(true);
        sources.set(level, damage);
        ServerPlayer player = new ServerPlayer(server, level, new GameProfile(uuid, "NexusFixture"));
        players.players.add(player);
        new TestListener(server, new DetachedConnection(), player, level, packets);
        Field immunity = ServerPlayer.class.getDeclaredField("spawnInvulnerableTime");
        immunity.setAccessible(true);
        immunity.setInt(player, 0);
        player.setSilent(true);
        level.entities.put(uuid, player);
        return player;
    }

    static void survivalSettings(EndDragonFightFixtureLevel level) throws Exception {
        var settings = new net.minecraft.world.level.LevelSettings("Epoch Nexus detached fixture", net.minecraft.world.level.GameType.SURVIVAL,
                false, net.minecraft.world.Difficulty.NORMAL, false, level.gameRules, net.minecraft.world.level.WorldDataConfiguration.DEFAULT);
        var data = NativeProjectileTest.allocate(net.minecraft.world.level.storage.PrimaryLevelData.class);
        Field settingsField = data.getClass().getDeclaredField("settings");
        settingsField.setAccessible(true);
        settingsField.set(data, settings);
        Field storage = net.minecraft.world.level.Level.class.getDeclaredField("levelData");
        storage.setAccessible(true);
        storage.set(level, data);
    }

    static void deathRules(EndDragonFightFixtureLevel level) throws Exception {
        survivalSettings(level);
        level.gameRules.getRule(net.minecraft.world.level.GameRules.RULE_KEEPINVENTORY).set(true, null);
        level.gameRules.getRule(net.minecraft.world.level.GameRules.RULE_SHOWDEATHMESSAGES).set(false, null);
        level.gameRules.getRule(net.minecraft.world.level.GameRules.RULE_DOMOBLOOT).set(false, null);
    }

    static void seedDeathEvents(ServerPlayer player, EndDragonFightFixtureLevel level) {
        net.minecraft.world.damagesource.DamageSource source = level.damageSources().fall();
        new net.minecraftforge.event.entity.living.LivingEvent(player).getListenerList();
        new net.minecraftforge.event.entity.living.LivingDeathEvent(player, source).getListenerList();
        new net.minecraftforge.event.entity.living.LootingLevelEvent(player, source, 0).getListenerList();
        new net.minecraftforge.event.entity.living.LivingDropsEvent(player, source, new ArrayList<>(), 0, false).getListenerList();
        new net.minecraftforge.event.entity.living.LivingExperienceDropEvent(player, null, 0).getListenerList();
        new net.minecraftforge.event.entity.player.PlayerEvent(player).getListenerList();
        new net.minecraftforge.event.entity.player.PlayerEvent.Clone(player, player, true).getListenerList();
    }

    static void lethalDamage(ServerPlayer player, EndDragonFightFixtureLevel level) {
        player.hurt(level.damageSources().fall(), 20.0F);
    }

    static void checkLastDeathLocation(ServerPlayer original, ServerPlayer cold) throws Exception {
        if (original.getLastDeathLocation().isEmpty()
                || !original.getLastDeathLocation().equals(cold.getLastDeathLocation())
                || !original.getLastDeathLocation().equals(EnvironmentTransfer.lastDeathLocation(EnvironmentTransfer.exportPlayer(original))))
            throw new AssertionError("Native LastDeathLocation did not persist through canonical capture and cold native load");
    }

    static ServerPlayer requestRespawn(ServerPlayer player) throws Exception {
        Field thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(player.getServer(), Thread.currentThread());
        var request = new net.minecraft.network.protocol.game.ServerboundClientCommandPacket(
                net.minecraft.network.protocol.game.ServerboundClientCommandPacket.Action.PERFORM_RESPAWN);
        player.connection.handleClientCommand(request);
        return player.connection.player;
    }

    static void rollMite(ThrownEnderpearl pearl) throws ReflectiveOperationException {
        Field random = Entity.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(pearl, new net.minecraft.world.level.levelgen.LegacyRandomSource(29L) {
            @Override public float nextFloat() { return 0.0F; }
        });
    }

    private static final class TestServer extends DedicatedServer {
        TestPlayers players;
        ServerScoreboard board;
        private TestServer() { super(null,null,null,null,null,null,null,null); }
        @Override public TextFilter createTextFilterForPlayer(ServerPlayer player) { return TextFilter.DUMMY; }
        @Override public DedicatedPlayerList getPlayerList() { return players; }
        @Override public net.minecraft.world.level.storage.loot.LootDataManager getLootData() {
            return new net.minecraft.world.level.storage.loot.LootDataManager();
        }
        @Override public ServerScoreboard getScoreboard() { return board; }
        @Override public net.minecraft.world.item.crafting.RecipeManager getRecipeManager() {
            return new net.minecraft.world.item.crafting.RecipeManager();
        }
        @Override public boolean isDedicatedServer() { return false; }
        @Override public boolean isHardcore() { return false; }
        @Override public boolean enforceSecureProfile() { return false; }
    }

    private static final class TestPlayers extends DedicatedPlayerList {
        List<ServerPlayer> players;
        ServerStatsCounter stats;
        PlayerAdvancements advancements;
        private TestPlayers() { super(null,null,null); }
        @Override public List<ServerPlayer> getPlayers() { return players; }
        @Override public ServerStatsCounter getPlayerStats(Player player) { return stats; }
        @Override public PlayerAdvancements getPlayerAdvancements(ServerPlayer player) { return advancements; }
        @Override public ServerPlayer respawn(ServerPlayer previous, boolean keepEverything) {
            if (keepEverything)
                throw new AssertionError("Unexpected detached native respawn request");
            EndDragonFightFixtureLevel level = (EndDragonFightFixtureLevel) previous.getCommandSenderWorld();
            ServerPlayer current = new ServerPlayer(previous.getServer(), level, previous.getGameProfile());
            current.connection = previous.connection;
            current.restoreFrom(previous, keepEverything);
            players.set(0, current);
            level.entities.put(current.getUUID(), current);
            return current;
        }
    }

    private static final class DetachedConnection extends Connection {
        DetachedConnection() { super(PacketFlow.SERVERBOUND); }
        @Override public boolean isConnected() { return true; }
    }

    private static final class TestListener extends ServerGamePacketListenerImpl {
        private final List<Vec3> packets;
        private final EndDragonFightFixtureLevel level;
        TestListener(MinecraftServer server, Connection connection, ServerPlayer player, EndDragonFightFixtureLevel level, List<Vec3> packets) {
            super(server, connection, player);
            this.level = level;
            this.packets = packets;
        }
        @Override public void send(Packet<?> packet) {
            if (packet instanceof ClientboundPlayerCombatKillPacket) level.pearlDeathPackets++;
            if (packet instanceof ClientboundPlayerPositionPacket move) {
                packets.add(new Vec3(move.getX(), move.getY(), move.getZ()));
                Runnable callback = level.afterPlayerMove;
                level.afterPlayerMove = null;
                if (callback != null) callback.run();
            }
        }
    }
}
