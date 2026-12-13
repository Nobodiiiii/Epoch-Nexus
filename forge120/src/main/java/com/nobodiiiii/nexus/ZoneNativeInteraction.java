package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraftforge.common.ForgeMod;
import net.minecraft.world.entity.RelativeMovement;

import java.util.Set;

final class ZoneNativeInteraction {
    static double blockReach(Player player) {
        return Math.min(ZoneInteractionRules.MAX_REACH, player.getAttributeValue(ForgeMod.BLOCK_REACH.get()));
    }

    static double entityReach(Player player) {
        return Math.min(ZoneInteractionRules.MAX_REACH, player.getAttributeValue(ForgeMod.ENTITY_REACH.get()));
    }

    static void breakAction(ServerPlayer player, ServerLevel level, BlockHitResult hit, ServerboundPlayerActionPacket.Action action) {
        player.gameMode.handleBlockBreakAction(hit.getBlockPos(), action, hit.getDirection(), level.getMaxBuildHeight(), 0);
    }

    static void relocateContinuation(ServerPlayer player) {
        player.connection.teleport(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(),
            Set.of(RelativeMovement.Y_ROT, RelativeMovement.X_ROT));
    }

    private ZoneNativeInteraction() {}
}
