package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Vanilla client cursor hit-target gating for cross-world gameplay.
 * Intentionally relies only on vanilla Minecraft hitResult/aiming and world ownership,
 * with zero dependency on cross-version frame rendering or camera projection.
 */
final class ZoneCursorTarget {
    private ZoneCursorTarget() {}

    static boolean rejectHit(Minecraft game) {
        if (WorldAccess.zoneObserver()) return true;
        if (game.player == null || game.level == null || game.level.dimension() != Level.OVERWORLD) return false;
        var server = game.getSingleplayerServer();
        if (game.hitResult instanceof MovingPlots.SpaceHit moving) return !moving.materialHere;
        if (game.hitResult instanceof EntityHitResult hit)
            return !ZoneWorld.roaming(hit.getEntity().getId())
                && !ZoneTicketManager.clientOwns(server, hit.getEntity().getRootVehicle().blockPosition());
        return game.hitResult instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK
            && !ZoneTicketManager.clientOwns(server, hit.getBlockPos());
    }

    /** Let native input and inventory code run on a confirmed foreign block.
     * This grants no permission to attack or use the projected state. */
    static boolean canPick(Minecraft game) {
        if (!ZoneLocalSession.ownsNativePlayer() || ZoneInputRouter.blocked() || game.player==null
                || !(game.hitResult instanceof BlockHitResult hit) || hit.getType()!=HitResult.Type.BLOCK
                || hit instanceof ModernTerrain.ProjectedHit) return false;
        var box=ModernTerrain.session(game.level);
        return box!=null && box.live() && !box.owns(game.level,hit.getBlockPos());
    }

    static boolean rejectPlacement(Player player, InteractionHand hand, BlockHitResult hit) {
        // Denying the loader event also skips onItemUseFirst. A split hand
        // defers only the later item stage, just like its server dispatch.
        if (ZoneHeldUse.splitPrediction(player,hand,hit)) return false;
        var server = Minecraft.getInstance().getSingleplayerServer();
        if (!ZoneTicketManager.controlsClient(server) || player.getCommandSenderWorld().dimension() != Level.OVERWORLD) return false;
        boolean denied = ZoneTicketManager.hasBox(server.overworld())
            ? player.getItemInHand(hand).getItem() instanceof BlockItem
                && !ZoneTicketManager.localBoxPlacement(player, hand, hit, pos -> ZoneTicketManager.clientOwns(server, pos))
            : ZoneTicketManager.rejectPlacement(player, hand, hit, pos -> ZoneTicketManager.clientOwns(server, pos));
        if (denied) ZoneNativeUse.deniedPrediction(player, hand, hit);
        return denied;
    }
}
