package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import io.netty.buffer.Unpooled;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.BlockHitResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;

import static com.nobodiiiii.nexus.zone.ZonePlayerMotion.*;
import static org.lwjgl.glfw.GLFW.*;

/** Real mapped packets, player and key bindings on detached clients and servers. */
final class ZoneMovementHandoffTest {
    static void run() throws Exception {
        bindForgeAttributes();
        var level = EndDragonFightFixtureLevel.create(83L);
        PearlPlayerFixturePlatform.survivalSettings(level);
        var server = PearlPlayerFixturePlatform.player(level, UUID.randomUUID(), new ArrayList<>());
        var minecraft = NativeProjectileTest.allocate(Minecraft.class);
        set(Minecraft.class, minecraft, "gameThread", Thread.currentThread());
        set(Minecraft.class, null, "instance", minecraft);
        var player = detachedPlayer();
        minecraft.player = player;
        var listener = NativeProjectileTest.allocate(ClientPacketListener.class);
        set(ClientPacketListener.class, listener, "minecraft", minecraft);
        var connection = new DetachedConnection();
        set(ClientPacketListener.class, listener, "connection", connection);
        set(LocalPlayer.class, player, "connection", listener);

        var options = options();
        player.input = new KeyboardInput(options);
        var physical = new HashSet<InputConstants.Key>();
        physical.add(options.keyUp.getKey());
        physical.add(options.keySprint.getKey());
        physical.add(options.keyJump.getKey());
        physical.add(options.keyAttack.getKey());

        var run = new ZonePlayerMotion(0.412287314, 0.32676544, -0.1830711, 0, "STANDING", SPRINTING);
        arrival(minecraft, listener, 2, 16.13, run);
        ZonePlayerKinematics.restore(server, run);
        check(server.isSprinting() && speed(server, run), "目标服务端还原精确三维速度与疾跑");
        ZoneNativeInput.applyArrival(player, options, false, true, physical::contains);
        check(ZoneNativeInput.holdLocalTick() && player.getDeltaMovement().equals(Vec3.ZERO) && !options.keyUp.isDown(),
            "焦点未切入时，原生 AI tick 仍被冻结，按键尚未接续");
        ZoneNativeInput.applyArrival(player, options, true, true, physical::contains);
        check(!ZoneNativeInput.holdLocalTick() && speed(player, run) && player.isSprinting() && player.getX() == 16.13,
            "绝对位置包后、首个原生 tick 前恢复速度和疾跑");
        checkObserverPlacement(level, player, server, connection, true);
        check(player.input.up && player.input.forwardImpulse > 0 && player.input.jumping && options.keySprint.isDown()
                && options.keyAttack.isDown() && !options.keyAttack.consumeClick(),
            "首帧原生输入含自定义前进、疾跑、跳跃与鼠标按住状态，且没有额外点击");
        nativeKeyboardTick(player.input);
        check(player.input.up && player.input.forwardImpulse > 0 && player.input.jumping && player.isSprinting(),
            "首轮原生 KeyboardInput.tick 保留疾跑所需前进输入");
        ZoneNativeInput.reconcileHeld(true, physical::contains);
        check(options.keyUp.isDown() && options.keyAttack.isDown(), "物理键持续按住时保持");
        physical.remove(options.keyUp.getKey());
        ZoneNativeInput.reconcileHeld(true, physical::contains);
        check(!options.keyUp.isDown() && options.keyJump.isDown(), "物理松手仅清除对应键");
        ZoneNativeInput.mouse(GLFW_MOUSE_BUTTON_RIGHT, GLFW_RELEASE);
        check(!options.keyAttack.isDown(), "原生鼠标释放事件立即撤掉接续状态");
        ZoneNativeInput.reconcileHeld(true, physical::contains);
        check(!options.keyAttack.isDown(), "同一获权代次不会重新借入已释放的键");
        minecraft.screen = NativeProjectileTest.allocate(net.minecraft.client.gui.screens.TitleScreen.class);
        ZoneNativeInput.checkHeldContext(minecraft, false);
        check(!options.keySprint.isDown() && !options.keyJump.isDown(), "打开界面释放全部接续键");
        minecraft.screen = null;

        physical.clear();
        physical.add(options.keyShift.getKey());
        var crouch = new ZonePlayerMotion(-0.1214523, -0.1815351, 0.062543, 1.75f, "CROUCHING", SHIFT | FLYING);
        arrival(minecraft, listener, 3, 15.87, crouch);
        server.getAbilities().mayfly = player.getAbilities().mayfly = true;
        ZonePlayerKinematics.restore(server, crouch);
        ZoneNativeInput.applyArrival(player, options, true, true, physical::contains);
        check(speed(server, crouch) && speed(player, crouch) && player.fallDistance == 1.75f && server.fallDistance == 1.75f
            && player.isCrouching() && player.input.shiftKeyDown && server.isShiftKeyDown()
            && player.getAbilities().flying && server.getAbilities().flying && player.getX() == 15.87,
            "返程保留负向速度、落距、潜行、原生飞行能力");
        checkObserverPlacement(level, player, server, connection, false);
        // The detached Minecraft's window is inactive. No Win32 or GLFW calls are needed to verify revocation.
        ZoneNativeInput.checkHeldContext(minecraft, false);
        check(!options.keyShift.isDown(), "窗口失焦清除 ToggleKeyMapping 的接续状态");

        var glide = new ZonePlayerMotion(0.9, -0.24, -0.54, 0, "FALL_FLYING", FALL_FLYING);
        arrival(minecraft, listener, 4, 16.4, glide);
        ZonePlayerKinematics.restore(server, glide);
        ZoneNativeInput.applyArrival(player, options, true, true, physical::contains);
        check(server.isFallFlying() && player.isFallFlying() && player.getPose() == Pose.FALL_FLYING && speed(player, glide),
            "双端鞘翅状态和滑翔速度恢复");
        WorldAccess.zonePlayerOwner(false);
        ZoneNativeInput.checkHeldContext(minecraft, false);
        check(!options.keyShift.isDown(), "降级为观察端立即清除接续状态");
        ZoneNativeInput.reset();
        ZoneNativeInput.clearHeld();
        WorldAccess.clearZonePlayerOwner();
        set(Minecraft.class, null, "instance", null);
        check(connection.packets == 6, "三个原生绝对位置包各自确认并发回坐标");

        System.out.println("PASS 原生位置包清速后的双向恢复、首 tick 疾跑潜行、飞行、改键及 GUI/失焦/观察端释放");
    }

    private static void checkObserverPlacement(EndDragonFightFixtureLevel level, LocalPlayer client, Player server,
                                                DetachedConnection connection, boolean local) throws Exception {
        var cases = new float[][] {{0, 0}, {180, 0}, {90, 0}, {-90, 0}, {22, -80}, {110, 83}, {44, 0}, {46, 0}, {0, 44}, {0, 46}};
        var reached = java.util.EnumSet.noneOf(Direction.class);
        for (int i = 0; i < cases.length; i++) {
            float yaw = cases[i][0], pitch = cases[i][1];
            client.setYRot(yaw);
            client.setXRot(pitch);
            var look = ZoneInteractionLook.capture(client);
            server.setYRot(yaw + 90);
            server.setXRot(-pitch);
            server.setYHeadRot(yaw + 90);
            if (local) {
                connection.lastLook = null;
                check(look.useLocally(client, false) && connection.lastLook != null, "区内首批放置必须先发点击当时的旋转");
                var packet = connection.lastLook;
                server.setYRot(packet.getYRot(server.getYRot()));
                server.setXRot(packet.getXRot(server.getXRot()));
                ZoneInteractionLook.syncPlacementView((net.minecraft.server.level.ServerPlayer) server);
            } else {
                var body = new com.google.gson.JsonObject();
                look.write(body);
                ZoneInteractionLook.read(body).placeRemote((net.minecraft.server.level.ServerPlayer) server, server.position());
                check(server.getYHeadRot() == yaw, "跨界定向放置必须同步观察者的头部角度");
            }
            var position = new BlockPos(24 + i, 71, local ? 2 : 4);
            level.recordBoundary(position);
            var hit = new BlockHitResult(Vec3.atCenterOf(position), Direction.UP, position, false);
            var context = new BlockPlaceContext(level, server, InteractionHand.MAIN_HAND,
                new net.minecraft.world.item.ItemStack(Blocks.OBSERVER), hit);
            var expected = Direction.orderedByNearest(client)[0];
            reached.add(expected);
            for (var block : java.util.List.of(Blocks.OBSERVER, Blocks.DISPENSER, Blocks.PISTON)) {
                var state = block.getStateForPlacement(context);
                check(state != null, "原生定向方块须得到放置状态");
                level.setBlock(position, state, 3);
                var captured = NbtUtils.writeBlockState(level.getBlockState(position));
                var disk = new ByteArrayOutputStream();
                NbtIo.writeCompressed(captured, disk);
                var reloaded = NbtIo.readCompressed(new ByteArrayInputStream(disk.toByteArray()));
                var facing = block == Blocks.OBSERVER ? expected : expected.getOpposite();
                check(reloaded.getCompound("Properties").getString("facing").equals(facing.getSerializedName())
                    && level.getBlockState(position).getValue(BlockStateProperties.FACING) == facing,
                    "放置 " + block + " 的原生 FACING 与点击时视线不一致 " + yaw + "/" + pitch);
            }
        }
        check(reached.size() == 6, "放置回归须涵盖 6 个原生定向");
        System.out.println(local ? "PASS 交接后原生定向放置旋转包、6 向与 NBT" : "PASS 跨界点击视线、6 向定向放置与 NBT");
    }

    private static void arrival(Minecraft game, ClientPacketListener listener, long epoch, double x, ZonePlayerMotion motion) {
        WorldAccess.zonePlayerOwner(true);
        ZoneNativeInput.expectArrival(epoch);
        ZoneNativeInput.arm("main", epoch, 10);
        game.player.setDeltaMovement(0.2, 0.3, 0.4);
        var position = new FriendlyByteBuf(Unpooled.buffer());
        var ordered = new FriendlyByteBuf(Unpooled.buffer());
        var marker = new FriendlyByteBuf(Unpooled.buffer());
        try {
            position.writeDouble(x).writeDouble(70).writeDouble(3.4).writeFloat(70).writeFloat(0).writeByte(0);
            position.writeVarInt((int) epoch).writeBoolean(false);
            listener.handleMovePlayer(new ClientboundPlayerPositionPacket(position));
            check(game.player.getDeltaMovement().equals(Vec3.ZERO), "原版绝对位置包确实清掉三维速度");
            new ZoneNativeInput.Marker(epoch - 1, 10, true, motion).encode(marker);
            var source = ZoneNativeInput.Marker.decode(marker).motion();
            new ZoneNativeInput.Arrival(game.player.getId(), epoch, source, true).encode(ordered);
            ZoneNativeInput.receiveArrival(game, ZoneNativeInput.Arrival.decode(ordered));
        } finally {
            position.release();
            ordered.release();
            marker.release();
        }
    }

    private static boolean speed(Player player, ZonePlayerMotion motion) {
        return player.getDeltaMovement().equals(new Vec3(motion.vx, motion.vy, motion.vz));
    }

    private static void nativeKeyboardTick(net.minecraft.client.player.Input input) throws Exception {
        try { KeyboardInput.class.getMethod("tick", boolean.class, float.class).invoke(input, false, 1.0f); }
        catch (NoSuchMethodException older) { KeyboardInput.class.getMethod("tick", boolean.class).invoke(input, false); }
    }

    private static Options options() throws Exception {
        var options = NativeProjectileTest.allocate(Options.class);
        binding(options, "keyUp", InputConstants.Type.KEYSYM, GLFW_KEY_I);
        binding(options, "keyDown", InputConstants.Type.KEYSYM, GLFW_KEY_K);
        binding(options, "keyLeft", InputConstants.Type.KEYSYM, GLFW_KEY_J);
        binding(options, "keyRight", InputConstants.Type.KEYSYM, GLFW_KEY_L);
        binding(options, "keyJump", InputConstants.Type.KEYSYM, GLFW_KEY_SPACE);
        binding(options, "keySprint", InputConstants.Type.KEYSYM, GLFW_KEY_RIGHT_CONTROL);
        set(Options.class, options, "keyShift", new ToggleKeyMapping("nexus.test.shift", GLFW_KEY_RIGHT_SHIFT, "key.categories.movement", () -> true));
        binding(options, "keyAttack", InputConstants.Type.MOUSE, GLFW_MOUSE_BUTTON_RIGHT);
        binding(options, "keyUse", InputConstants.Type.MOUSE, GLFW_MOUSE_BUTTON_LEFT);
        return options;
    }

    private static void binding(Options options, String field, InputConstants.Type type, int key) throws Exception {
        set(Options.class, options, field, new KeyMapping("nexus.test." + field, type, key, "key.categories.movement"));
    }

    @SuppressWarnings("unchecked")
    private static LocalPlayer detachedPlayer() throws Exception {
        var player = NativeProjectileTest.allocate(DetachedPlayer.class);
        var data = new SynchedEntityData(player);
        data.define((EntityDataAccessor<Byte>) field(Entity.class, "DATA_SHARED_FLAGS_ID").get(null), (byte) 0);
        data.define((EntityDataAccessor<Pose>) field(Entity.class, "DATA_POSE").get(null), Pose.STANDING);
        set(Entity.class, player, "entityData", data);
        set(Entity.class, player, "blockPosition", new BlockPos(15, 70, 3));
        set(Entity.class, player, "chunkPosition", new ChunkPos(0, 0));
        set(Entity.class, player, "levelCallback", EntityInLevelCallback.NULL);
        set(LivingEntity.class, player, "attributes", new AttributeMap(DefaultAttributes.getSupplier(EntityType.PLAYER)));
        set(Player.class, player, "abilities", new Abilities());
        try { set(Entity.class, player, "mainSupportingBlockPos", Optional.empty()); }
        catch (NoSuchFieldException older) { }
        player.setPos(15.89, 70, 3.4);
        return player;
    }

    private static final class DetachedPlayer extends LocalPlayer {
        private DetachedPlayer() { super(null, null, null, null, null, false, false); }
        @Override public void setPos(double x, double y, double z) {
            try { set(Entity.class, this, "position", new Vec3(x, y, z)); }
            catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
        @Override public void onSyncedDataUpdated(EntityDataAccessor<?> key) { }
    }

    private static final class DetachedConnection extends Connection {
        int packets;
        ServerboundMovePlayerPacket lastLook;
        DetachedConnection() { super(PacketFlow.CLIENTBOUND); }
        @Override public void send(Packet<?> packet) {
            if (packet instanceof ServerboundMovePlayerPacket.Rot look) lastLook = look;
            else packets++;
        }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void set(Class<?> type, Object object, String name, Object value) throws ReflectiveOperationException {
        field(type, name).set(object, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void bindForgeAttributes() throws ReflectiveOperationException {
        var field = net.minecraftforge.common.ForgeMod.class.getDeclaredField("ATTRIBUTES");
        field.setAccessible(true);
        Object attributes = field.get(null);
        var entries = net.minecraftforge.registries.DeferredRegister.class.getDeclaredField("entries");
        entries.setAccessible(true);
        @SuppressWarnings("unchecked")
        var registrations = (java.util.Map<net.minecraftforge.registries.RegistryObject<net.minecraft.world.entity.ai.attributes.Attribute>,
            java.util.function.Supplier<? extends net.minecraft.world.entity.ai.attributes.Attribute>>) entries.get(attributes);
        for (var entry : registrations.entrySet()) {
            if (!entry.getKey().isPresent()) UnknownNbtTest.bind(entry.getKey(), entry.getValue().get());
        }
    }
}
