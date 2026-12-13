package com.nobodiiiii.nexus;

import net.minecraft.server.level.ServerPlayer;

/** Native connection readiness used when capturing a player-owned pearl. */
final class NativePearlPlayerPlatform {
    private NativePearlPlayerPlatform() {}

    static boolean connected(ServerPlayer player) {
        return player.connection != null && player.connection.getConnection().isConnected();
    }
}
