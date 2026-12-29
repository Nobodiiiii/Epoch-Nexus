package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/** The view at a use edge, shared by the pick and by native placement. */
record ZoneInteractionLook(float yaw, float pitch) {
    ZoneInteractionLook {
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90)
            throw new IllegalArgumentException("无效的时区交互朝向");
    }

    static ZoneInteractionLook capture(Entity player) { return new ZoneInteractionLook(player.getYRot(), player.getXRot()); }

    Vec3 ray() { return Vec3.directionFromRotation(pitch, yaw); }

    void write(JsonObject data) {
        data.addProperty("yaw", yaw);
        data.addProperty("pitch", pitch);
    }

    static ZoneInteractionLook read(JsonObject data) {
        return new ZoneInteractionLook(data.get("yaw").getAsFloat(), data.get("pitch").getAsFloat());
    }

    record Observer(Vec3 position,ZoneInteractionLook look,float head) {
        static Observer capture(ServerPlayer player) {
            return new Observer(player.position(),ZoneInteractionLook.capture(player),player.getYHeadRot());
        }
        void restore(ServerPlayer player) {
            player.absMoveTo(position.x,position.y,position.z,look.yaw,look.pitch);
            player.setYHeadRot(head);
        }
    }

    void placeRemote(ServerPlayer player, Vec3 origin) {
        player.connection.teleport(origin.x, origin.y, origin.z, yaw, pitch);
        syncPlacementView(player);
    }

    static void syncPlacementView(ServerPlayer player) { player.setYHeadRot(player.getYRot()); }

    ServerboundMovePlayerPacket rotationPacket(boolean grounded) {
        return new ServerboundMovePlayerPacket.Rot(yaw, pitch, grounded);
    }

    boolean useLocally(LocalPlayer player, boolean attack) {
        // UseItemOn carries a hit and hand only. Send the click's look on the same ordered play connection first.
        if (!attack) player.connection.send(rotationPacket(HandoffFence.grounded(player)));
        return true;
    }
}
