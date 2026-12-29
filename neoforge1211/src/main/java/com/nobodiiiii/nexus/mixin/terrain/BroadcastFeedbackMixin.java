package com.nobodiiiii.nexus.mixin.terrain;

import com.llamalad7.mixinextras.sugar.Local;
import com.nobodiiiii.nexus.ZoneCrossInteraction;
import com.nobodiiiii.nexus.ZoneTicketManager;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Adjust only the exclusion argument. The final implementation owns distance and delivery. */
@Mixin(value = PlayerList.class, remap = false)
abstract class BroadcastFeedbackMixin {
    @ZoneTicketManager.NativeFeedback
    @ModifyVariable(method = "broadcast(Lnet/minecraft/world/entity/player/Player;DDDD" +
        "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/network/protocol/Packet;)V",
        at = @At("HEAD"), argsOnly = true, index = 1)
    private Player nexus$feedback(Player excluded, @Local(argsOnly = true) Packet<?> packet) {
        return ZoneCrossInteraction.feedbackExclusion(excluded, packet);
    }
}
