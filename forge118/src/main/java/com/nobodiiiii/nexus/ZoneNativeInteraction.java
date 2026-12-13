package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraftforge.common.ForgeMod;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket.RelativeArgument;

import java.util.Set;

final class ZoneNativeInteraction {
    static double blockReach(Player player) {
        return Math.min(ZoneInteractionRules.MAX_REACH, player.getAttributeValue(ForgeMod.REACH_DISTANCE.get()));
    }

    static double entityReach(Player player) {
        return Math.min(ZoneInteractionRules.MAX_REACH, player.getAttributeValue(ForgeMod.ATTACK_RANGE.get()));
    }

    static void breakAction(ServerPlayer player, ServerLevel level, BlockHitResult hit, ServerboundPlayerActionPacket.Action action) {
        player.gameMode.handleBlockBreakAction(hit.getBlockPos(), action, hit.getDirection(), level.getMaxBuildHeight());
    }

    static void relocateContinuation(ServerPlayer player) {
        player.connection.teleport(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(),
            Set.of(RelativeArgument.Y_ROT, RelativeArgument.X_ROT));
    }

    private ZoneNativeInteraction() {}
}
