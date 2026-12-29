package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.client.Options;
import net.minecraft.client.player.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;

import java.lang.reflect.Field;

import static com.nobodiiiii.nexus.zone.ZonePlayerMotion.*;

final class ZonePlayerKinematics {
    static ZonePlayerMotion capture(Player player) {
        var velocity = player.getDeltaMovement();
        int flags = (player.isSprinting() ? SPRINTING : 0) | (player.isShiftKeyDown() ? SHIFT : 0)
            | (player.isSwimming() ? SWIMMING : 0) | (player.isFallFlying() ? FALL_FLYING : 0)
            | (player.getAbilities().flying ? FLYING : 0) | (HandoffFence.grounded(player) ? ON_GROUND : 0);
        return new ZonePlayerMotion(velocity.x, velocity.y, velocity.z, player.fallDistance, player.getPose().name(), flags);
    }

    static void restore(Player player, ZonePlayerMotion state) {
        player.setOnGround(state.has(ON_GROUND));
        player.getAbilities().flying = player.getAbilities().mayfly && state.has(FLYING);
        player.setShiftKeyDown(state.has(SHIFT));
        player.setSprinting(state.has(SPRINTING));
        player.setSwimming(state.has(SWIMMING));
        if (state.has(FALL_FLYING) && !player.isFallFlying()) player.startFallFlying();
        if (!state.has(FALL_FLYING) && player.isFallFlying()) player.stopFallFlying();
        player.setPose(Pose.valueOf(state.pose));
        player.fallDistance = state.fall;
        restoreVelocity(player, state);
    }

    static void restoreVelocity(Player player, ZonePlayerMotion state) {
        player.setDeltaMovement(state.vx, state.vy, state.vz);
    }

    static void primeInput(Input input, Options options) {
        input.up = options.keyUp.isDown();
        input.down = options.keyDown.isDown();
        input.left = options.keyLeft.isDown();
        input.right = options.keyRight.isDown();
        input.forwardImpulse = (input.up ? 1 : 0) - (input.down ? 1 : 0);
        input.leftImpulse = (input.left ? 1 : 0) - (input.right ? 1 : 0);
        input.jumping = options.keyJump.isDown();
        input.shiftKeyDown = options.keyShift.isDown();
    }

    static void restoreLocal(LocalPlayer player, ZonePlayerMotion state, Options options) {
        restore(player, state);
        crouching(player,Pose.CROUCHING.name().equals(state.pose));
        // LocalPlayer reads the previous input before calling KeyboardInput.tick for the first time.
        primeInput(player.input, options);
    }

    static void crouching(LocalPlayer player, boolean value) {
        try { Client.CROUCHING.setBoolean(player,value); }
        catch (IllegalAccessException failure) { throw new IllegalStateException("无法恢复原生潜行姿态", failure); }
    }

    private static final class Client {
        static final Field CROUCHING = ZoneNativeMining.field(LocalPlayer.class, "crouching", "f_108601_");
    }

    private ZonePlayerKinematics() {}
}
