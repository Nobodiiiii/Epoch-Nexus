package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.ChunkSnapshot;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.protocol.InputEdge;
import com.nobodiiiii.nexus.protocol.InputState;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

import org.openjdk.nashorn.api.scripting.NashornScriptEngineFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

import static org.lwjgl.glfw.GLFW.*;

/** Checks the one added simulation predicate against each actual mapped Forge class. */
public final class ZoneTickGateTest {
    private static final String LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String CHUNK = "net/minecraft/world/level/chunk/LevelChunk";
    private static final String SRG = "m_183438_";
    private static final String BLOCK_SRG = "m_6978_";
    private static final String ENTITY_SRG = "m_8647_";
    private static final String DESCRIPTOR = "(J)Z";
    private static final String STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
    private static final String MUTATION = "(Lnet/minecraft/core/BlockPos;" + STATE + "Z)" + STATE;
    private static final String ENTITY_TICK = "(Lnet/minecraft/world/entity/Entity;)V";
    private static final String HOOK = "com/nobodiiiii/nexus/ZoneTicketManager";
    private static final String OBSERVER = "com/nobodiiiii/nexus/ZoneObserverSession";
    private static final String PLAYER = "net/minecraft/server/level/ServerPlayer";
    private static final String PLAYER_LIST = "net/minecraft/client/server/IntegratedPlayerList";
    private static final String PLAYER_SAVE = "(L" + PLAYER + ";)V";

    public static void main(String[] args) throws Exception {
        String mapping = Files.readString(Path.of(args[1]));
        check(mapping.contains("\tshouldTickBlocksAt " + DESCRIPTOR + " " + SRG), "Native tick predicate mapping changed");
        check(mapping.contains("\tsetBlockState " + MUTATION + " " + BLOCK_SRG), "Native block mutation mapping changed");
        check(mapping.contains("\ttickNonPassenger " + ENTITY_TICK + " " + ENTITY_SRG), "Native entity tick mapping changed");
        check(mapping.contains("\tdoTick ()V m_9240_") && mapping.contains("\tsave " + PLAYER_SAVE + " m_6765_"),
            "Native observer mapping changed");
        String script = Files.readString(Path.of(args[0]));
        verify(script, false);
        verify(script, true);
        verifyMutation(script, false);
        verifyMutation(script, true);
        verifyTileFences(script, false);
        verifyTileFences(script, true);
        verifyEntity(script, false);
        verifyEntity(script, true);
        verifyObserver(script, false);
        verifyObserver(script, true);
        verifyProjection(script, mapping, false);
        verifyProjection(script, mapping, true);
        verifyProjectionLifecycle(script, mapping, false);
        verifyProjectionLifecycle(script, mapping, true);
        verifyTerrainDraw(script, mapping, false);
        verifyTerrainDraw(script, mapping, true);
        verifySectionInputs();
        verifyParticleDraw(script, mapping, false);
        verifyParticleDraw(script, mapping, true);
        verifyParticleOrigins();
        verifyMirrorSignalReads(script, mapping, false);
        verifyMirrorSignalReads(script, mapping, true);
        verifyOverlay(script, mapping, false);
        verifyOverlay(script, mapping, true);
        verifyFrameSchedule(script, mapping, false);
        verifyFrameSchedule(script, mapping, true);
        verifyBorderless(script, mapping, false);
        verifyBorderless(script, mapping, true);
        verifyOverlayGlBridge(script, false);
        verifyOverlayGlBridge(script, true);
        verifySpawnGate(script, false);
        verifySpawnGate(script, true);
        verifyLanGuard(script, false);
        verifyLanGuard(script, true);
        verifyMechanicHooks(script, false);
        verifyMechanicHooks(script, true);
        verifyHandoffWake(script, mapping, false);
        verifyHandoffWake(script, mapping, true);
        verifyPause(script, mapping, false);
        verifyPause(script, mapping, true);
        verifyPlayerText(script, false);
        verifyPlayerText(script, true);
        verifyWindowInput(script, mapping, false);
        verifyWindowInput(script, mapping, true);
        verifyCrossInteractionHooks(script, false);
        verifyCrossInteractionHooks(script, true);
        verifyHandoffQueue();
        verifyPhysicalRoute();
        NexusPanelTest.run();
        verifyPreparedMotionRefresh();
        long center = ChunkPos.asLong(-2, 1), neighbor = ChunkPos.asLong(-1, 1);
        check(ZoneTicketManager.canTick(null, neighbor), "Ordinary worlds must keep vanilla tick admission");
        check(!ZoneTicketManager.ownsColumn(false, true, center, center)
            && ZoneTicketManager.ownsColumn(false, true, center, neighbor)
            && ZoneTicketManager.ownsColumn(false, false, center, center), "Main may only simulate outside the zone");
        check(ZoneTicketManager.ownsColumn(true, true, center, center)
            && !ZoneTicketManager.ownsColumn(true, true, center, neighbor)
            && !ZoneTicketManager.ownsColumn(true, false, center, center), "Special may only simulate its overworld column");
        verifyFrameAbi();
        verifyBoundaryStructures();
        ProjectileFixturePlatform.registerEntityDependencies();
        verifyRemoteScreenInput();
        verifyCloseRecovery();
        verifyLocalClock();
        ZoneMovementHandoffTest.run();
        verifyMechanicBoundary();
        verifyLightBoundary();
        verifyNativeSound();
        ZoneBoxEnvironmentTest.run();
        ZoneTakeoverRecoveryTest.main(new String[0]);
        System.out.println("PASS 区块 tick、镜像写入围栏的开发映射、生产映射、字节码栈和双域列归属");
    }

    private static void verifyPause(String script, String mapping, boolean production) throws Exception {
        String owner = "net/minecraft/client/server/IntegratedServer";
        String gate = "com/nobodiiiii/nexus/ZonePause";
        check(mapping.contains("\tisPaused ()Z m_91104_") && mapping.contains("\ttickPaused ()V m_174968_"),
            "Integrated server pause mappings changed");
        var tick = transform(script, production, owner, "sync_zone_pause", "tickServer", "m_5705_",
            "(Ljava/util/function/BooleanSupplier;)V", "isPaused", "m_91104_", "tickPaused", "m_174968_");
        check(hookCount(tick, gate, "serverPaused") == 1 && hookCount(tick, gate, "tickPaused") == 1
            && hookCount(tick, owner, production ? "m_174968_" : "tickPaused") == 1,
            "The paused server must retain vanilla keepalive and run the control pump exactly once");
        var client = nativeMethod("com/nobodiiiii/nexus/Nexus", null, "clientTick", "(Lnet/minecraftforge/event/TickEvent$ClientTickEvent;)V");
        check(hookCount(client, "net/minecraft/client/Minecraft", "setScreen") == 0,
            "A pending command must not dismiss the user's pause menu");
        var paused = nativeMethod(gate, null, "tickPaused", "(L" + owner + ";)V");
        check(hookCount(paused, "com/nobodiiiii/nexus/Nexus", "pollCommands") == 1 && hookCount(paused, "com/nobodiiiii/nexus/Nexus", "endServerTick") == 0,
            "Paused control cannot advance a normal server tick");
    }

    private static void verifyHandoffWake(String script, String mapping, boolean production) throws Exception {
        String server = "net/minecraft/server/MinecraftServer";
        String wake = "com/nobodiiiii/nexus/ZoneServerWake";
        String supplier = "Ljava/util/function/BooleanSupplier;";
        check(mapping.contains("\twaitUntilNextTick ()V m_130012_") && mapping.contains("\tmanagedBlock (" + supplier + ")V m_18701_"),
            "Handoff wait mappings changed");
        var wait = transform(script, production, server, "wake_zone_control", "waitUntilNextTick", "m_130012_", "()V",
            "managedBlock", "m_18701_");
        int wrapped = 0, nativeWait = 0, returns = 0;
        for (var instruction : wait.instructions) {
            if (instruction.getOpcode() == Opcodes.RETURN) returns++;
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(wake) && call.name.equals("waitCondition")) {
                wrapped++;
                check(call.desc.equals("(" + supplier + "L" + server + ";)" + supplier)
                    && call.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode receiver && receiver.var == 0
                    && call.getNext() instanceof MethodInsnNode next && next.owner.equals(server)
                    && next.name.equals(production ? "m_18701_" : "managedBlock"), "Only the native wait predicate is wrapped");
            }
            if (call.name.equals(production ? "m_18701_" : "managedBlock")) nativeWait++;
        }
        check(wrapped == 1 && nativeWait == 1 && returns == 1, "One wrapper preserves the native managed block and return");
        String packet = "Lnet/minecraft/network/protocol/Packet;";
        String listener = "Lnet/minecraft/network/PacketListener;";
        String queued = "lambda$ensureRunningOnSameThread$0";
        String queuedSrg = mapping.contains("\t" + queued + " (" + listener + packet + ")V m_131356_") ? "m_131356_" : "m_263899_";
        check(mapping.contains("\t" + queued + " (" + listener + packet + ")V " + queuedSrg), "Queued packet mapping changed");
        var queue = transform(script, production, "net/minecraft/network/protocol/PacketUtils", "fence_queued_zone_packets",
            queued, queuedSrg, "(" + listener + packet + ")V", "handle", "m_5797_");
        var direct = transform(script, production, "net/minecraft/network/Connection", "fence_direct_zone_packets",
            "genericsFtw", "m_129517_", "(" + packet + listener + ")V", "handle", "m_5797_");
        for (MethodNode method : List.of(queue, direct)) {
            String callback = method == queue ? "dispatchPacket" : "receivePacket";
            long guards = java.util.Arrays.stream(method.instructions.toArray()).filter(node -> node instanceof MethodInsnNode call
                && call.owner.equals(wake) && call.name.equals(callback)).count();
            check(guards == 1 && method.visibleAnnotations.stream().anyMatch(a -> a.desc.equals("L" + wake + "$PacketFence;")),
                "One installed packet fence covers native dispatch");
        }
        var end = nativeMethod("com/nobodiiiii/nexus/Nexus", null, "endServerTick", "(L" + server + ";)V");
        check(java.util.Arrays.stream(end.instructions.toArray()).filter(node -> node instanceof MethodInsnNode call
            && call.owner.equals(wake) && call.name.equals("drain")).count() == 1, "Forge END tick drains the control queue");
        if (production) System.out.println("PASS handoff wait and packet fences, dev/SRG anchors and original tick return"
            + (System.getProperty("nexus.audit.handoffSrg") == null ? " (TSRG mapping)" : " (actual SRG JAR)"));
    }

    private static void verifyProjectionLifecycle(String script, String mapping, boolean production) throws Exception {
        var stop = transform(script, production, "net/minecraft/server/MinecraftServer", "drain_projection_before_stop",
            "stopServer", "m_7041_", "()V");
        check(stop.instructions.getFirst() instanceof MethodInsnNode stopped && stopped.name.equals("nativeStopping"),
            "Projection drain starts before vanilla stop, even when Forge's stopping event is skipped");
        check(mapping.contains("\tstorageSource f_129744_"), "Native directory-lock access mapping changed");
        var cache = transform(script, production, "net/minecraft/server/level/ChunkMap", "avoid_saving_unvalidated_projection_cache",
            "save", "m_140258_", "(Lnet/minecraft/world/level/chunk/ChunkAccess;)Z");
        check(cache.instructions.getFirst().getNext() instanceof MethodInsnNode guard && guard.name.equals("canSaveProjectionChunk")
            && cache.instructions.getFirst().getNext().getNext().getNext().getNext().getOpcode() == Opcodes.IRETURN,
            "Projection drain exits the native cache write before serialization");
        if (mapping.contains("\tdoWorldLoad ")) {
            String storage = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;";
            var access = transform(script, production, "net/minecraft/client/gui/screens/worldselection/WorldOpenFlows",
                "track_projection_storage", "createWorldAccess", "m_233155_", "(Ljava/lang/String;)" + storage);
            for (var instruction : access.instructions) if (instruction.getOpcode() == Opcodes.ARETURN)
                check(instruction.getPrevious() instanceof MethodInsnNode track && track.name.equals("track"),
                    "Every asynchronously acquired native storage handle is tracked");
            var load = transform(script, production, "net/minecraft/client/Minecraft", "reject_canceled_projection_start",
                "doWorldLoad", "m_261031_", "(Ljava/lang/String;" + storage
                    + "Lnet/minecraft/server/packs/repository/PackRepository;Lnet/minecraft/server/WorldStem;Z)V");
            check(load.instructions.getFirst().getNext().getNext() instanceof MethodInsnNode start && start.name.equals("start"),
                "Canceled asynchronous callback is fenced before Minecraft starts the server");
        }
    }

    private static void verifyPlayerText(String script, boolean production) throws Exception {
        check(!script.contains("relay_player_") && !script.contains("owner_mode_"), "Chat and F3+F4 retain their native entry points");
        if (script.contains("fence_chat_command_task")) {
            var queued = transform(script, production, "net/minecraft/server/network/ServerGamePacketListenerImpl",
                "fence_chat_command_task", "handleChatCommand", "m_214047_",
                "(Lnet/minecraft/network/protocol/game/ServerboundChatCommandPacket;)V", "submit", "m_18707_");
            check(hookCount(queued, "com/nobodiiiii/nexus/ZoneServerWake", "submitChatCommand") == 1, "Commands retain the server authority fence");
        }
    }

    private static long hookCount(MethodNode method, String owner, String name) {
        return java.util.Arrays.stream(method.instructions.toArray()).filter(node -> node instanceof MethodInsnNode call
            && call.owner.equals(owner) && call.name.equals(name)).count();
    }

    private static void verifyBorderless(String script, String mapping, boolean production) throws Exception {
        String owner = "com/mojang/blaze3d/platform/Window", api = "com/nobodiiiii/nexus/BorderlessWindow";
        String init = "(Lcom/mojang/blaze3d/platform/WindowEventHandler;Lcom/mojang/blaze3d/platform/ScreenManager;"
            + "Lcom/mojang/blaze3d/platform/DisplayData;Ljava/lang/String;Ljava/lang/String;)V";
        check(mapping.contains("\tsetMode ()V m_85453_") && mapping.contains("\tactuallyFullscreen f_85356_"),
            "Fullscreen mapping changed");
        var startup = transform(script, production, owner, "nexus_window_startup", "<init>", "<init>", init);
        var mode = transform(script, production, owner, "nexus_window_mode", "setMode", "m_85453_", "()V");
        check(hookCount(startup, api, "startupMonitor") == 1 && hookCount(mode, api, "previousMonitor") == 1
            && hookCount(mode, api, "desktopMode") == 1 && hookCount(mode, api, "prepareMonitor") == 2
            && hookCount(mode, "org/lwjgl/glfw/GLFW", "glfwGetWindowMonitor") == 1,
            "Startup, F11 and video settings must all use the windowed monitor path");
        var calls = new java.util.ArrayList<String>();
        for (var method : List.of(startup, mode)) for (var node : method.instructions) {
            if (!(node instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(api)) {
                check(call.getOpcode() == Opcodes.INVOKESTATIC, "Window call must be static");
                nativeMethod(api, null, call.name, call.desc);
                if (call.name.equals("prepareMonitor")) calls.add(call.name);
            } else if (call.owner.equals(api + "$Placement")) {
                check(call.getOpcode() == Opcodes.INVOKEVIRTUAL, "Placement must be read from the local instance");
                nativeMethod(call.owner, null, call.name, call.desc);
                calls.add(call.name);
            } else if (method == mode && call.owner.equals("org/lwjgl/glfw/GLFW") && call.name.equals("glfwSetWindowMonitor")) {
                check(call.desc.equals("(JJIIIII)V") && call.getOpcode() == Opcodes.INVOKESTATIC,
                    "IMBlocker WindowsFullScreenPatch requires the original GLFW invocation");
                calls.add(call.name);
            }
        }
        var expected = List.of("prepareMonitor", "handle", "monitor", "x", "y", "width", "height", "refresh",
            "glfwSetWindowMonitor", "finish");
        check(calls.equals(java.util.stream.Stream.concat(expected.stream(), expected.stream()).toList()),
            "Both setMode branches must preserve the IMBlocker injection point and argument order");
    }

    private static void verifyFrameSchedule(String script, String mapping, boolean production) throws Exception {
        String minecraft = "net/minecraft/client/Minecraft", presenter = "com/nobodiiiii/nexus/ZoneFramePresenter";
        String pace = mapping.contains("\tlimitDisplayFPS (I)V limitDisplayFPS") ? "limitDisplayFPS" : "m_69830_";
        check(mapping.contains("\trunTick (Z)V m_91383_") && mapping.contains("\trender (FJZ)V m_109093_")
            && mapping.contains("\tlimitDisplayFPS (I)V " + pace) && mapping.contains("\tblitToScreen (II)V m_83938_"),
            "Frame scheduler mappings changed");
        var method = transform(script, production, minecraft, "schedule_zone_frame", "runTick", "m_91383_", "(Z)V",
            "bindWrite", "m_83947_", "render", "m_109093_", "limitDisplayFPS", pace, "blitToScreen", "m_83938_", "updateDisplay", "m_85435_");
        var hooks = new java.util.ArrayList<String>();
        for (var instruction : method.instructions) if (instruction instanceof MethodInsnNode call && call.owner.equals(presenter)) {
            check(call.getOpcode() == Opcodes.INVOKESTATIC, "Frame hook must preserve the native call stack");
            hooks.add(call.name + call.desc);
        }
        check(hooks.equals(List.of("bindFrameTarget(Lcom/mojang/blaze3d/pipeline/RenderTarget;Z)V", "renderWorld(Lnet/minecraft/client/renderer/GameRenderer;FJZ)V",
            "present(Lcom/mojang/blaze3d/pipeline/RenderTarget;II)V", "swap(Lcom/mojang/blaze3d/platform/Window;)V",
            "limit(I)V")), "Apply native geometry before binding the render target");
        check(!script.contains("zone_hidden_framebuffer_callback") && !script.contains("zone_native_gui_scale")
            && !script.contains("zone_logical_window_"), "Both clients keep their original framebuffer, logical size and GUI scaling callbacks");
        var light = transform(script, production, "net/minecraft/client/multiplayer/ClientChunkCache", "invalidate_zone_prewarm_light",
            "onLightUpdate", "m_6506_", "(Lnet/minecraft/world/level/LightLayer;Lnet/minecraft/core/SectionPos;)V");
        check(light.instructions.getFirst() instanceof MethodInsnNode call && call.owner.equals(presenter) && call.name.equals("lightChanged"),
            "Client light changes invalidate prewarm input versions");
        var close = transform(script, production, minecraft, "shutdown_zone_frames", "close", "close", "()V");
        var entry = close.instructions.getFirst();
        check(entry instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && load.var == 0
            && entry.getNext() instanceof MethodInsnNode shutdown && shutdown.getOpcode() == Opcodes.INVOKESTATIC
            && shutdown.owner.equals(presenter) && shutdown.name.equals("shutdown")
            && shutdown.desc.equals("(Lnet/minecraft/client/Minecraft;)V") && hookCount(close, presenter, "shutdown") == 1,
            "Stop event posts and release shared contexts before native client teardown");
        if (production) System.out.println("PASS one dev/SRG runTick hook each for native render, final blit and wakeable pacing");
    }

    private static void verifyHandoffQueue() throws InterruptedException {
        var queue = new ZoneHandoffControl.SafePoint<Object>();
        Object server = new Object();
        var parked = new CountDownLatch(1);
        var applied = new CountDownLatch(1);
        var vanillaDone = new AtomicBoolean();
        var calls = new AtomicInteger();
        var serverThread = new Thread(() -> {
            var thread = Thread.currentThread();
            var condition = queue.condition(vanillaDone::get, server, thread, () -> true);
            parked.countDown();
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(3));
            check(!condition.getAsBoolean(), "A handoff task must not end the vanilla wait");
            vanillaDone.set(true);
            check(condition.getAsBoolean(), "The vanilla deadline must still end the wait");
        }, "Epoch Nexus safe point audit");
        serverThread.start();
        check(parked.await(2, TimeUnit.SECONDS), "Audit server did not park");
        check(queue.enqueue(server, serverThread, () -> {
            check(Thread.currentThread() == serverThread, "Control work escaped the server safe point");
            calls.incrementAndGet();
            applied.countDown();
        }), "Bounded safe point queue rejected one command");
        queue.drain(server, serverThread, () -> true);
        check(applied.await(2, TimeUnit.SECONDS), "Unpark did not wake the server before its fallback deadline");
        serverThread.join(2_000);
        check(!serverThread.isAlive() && calls.get() == 1 && vanillaDone.get(), "Control task and original wait completion must each run once");

        var thread = Thread.currentThread();
        var tickEnd = new ZoneHandoffControl.SafePoint<Object>();
        check(tickEnd.enqueue(server, thread, calls::incrementAndGet), "Could not queue an END tick control task");
        check(tickEnd.condition(() -> true, server, thread, () -> true).getAsBoolean() && calls.get() == 1,
            "The native deadline takes priority over queued work");
        tickEnd.drain(server, thread, () -> true);
        check(calls.get() == 2, "Tick END consumes work left at the deadline");
        var priority = new ZoneHandoffControl.SafePoint<Object>();
        var handoffRan = new AtomicBoolean();
        for (int i = 0; i < ZoneHandoffControl.QUEUE_SIZE; i++)
            check(priority.enqueue(server, thread, () -> check(handoffRan.get(), "Ordinary work ran before the handoff")),
                "Could not fill ordinary queue");
        check(priority.enqueueHandoff(server, thread, () -> handoffRan.set(true)), "Ordinary work consumed the handoff budget");
        priority.drain(server, thread, () -> true);
        check(handoffRan.get(), "The urgent native command was starved");
    }

    private static void verifyWindowInput(String script, String mapping, boolean production) throws Exception {
        String[][] callbacks = {
            {"KeyboardHandler", "key", "keyPress", "m_90893_", "(JIIII)V"},
            {"KeyboardHandler", "character", "charTyped", "m_90889_", "(JII)V"},
            {"MouseHandler", "button", "onPress", "m_91530_", "(JIII)V"},
            {"MouseHandler", "cursor", "onMove", "m_91561_", "(JDD)V"},
            {"MouseHandler", "scroll", "onScroll", "m_91526_", "(JDD)V"},
            {"MouseHandler", "turn", "turnPlayer", "m_91523_", "()V"},
            {"Minecraft", "focus", "setWindowActive", "m_7440_", "(Z)V"}
        };
        for (String[] callback : callbacks) {
            String owner = "net/minecraft/client/" + callback[0];
            String route = callback[1], desc = callback[4];
            check(mapping.contains("\t" + callback[2] + " " + desc + " " + callback[3]), "Native device mapping " + route);
            var method = transform(script, production, owner, "route_window_" + route, callback[2], callback[3], desc, "turn", "m_19884_");
            int hooks = 0;
            for (var i : method.instructions) {
                if (!(i instanceof MethodInsnNode call) || !call.owner.equals("com/nobodiiiii/nexus/ZoneInputRouter")) continue;
                if (route.equals("turn") && call.name.equals("turnAllowed")) {
                    check(i.getNext().getOpcode() == Opcodes.IFNE, "Native smoothing must also stop while the cursor primes");
                    continue;
                }
                check(call.name.equals(route) && call.getOpcode() == Opcodes.INVOKESTATIC, "Device must enter the common router");
                if (route.equals("focus")) check(i.getNext().getOpcode() == Opcodes.RETURN, "Focus releases after the native state changes");
                else if (route.equals("turn")) check(call.desc.equals("(Lnet/minecraft/client/player/LocalPlayer;DD)V"),
                    "Mouse motion must use the arguments already filtered by vanilla");
                else {
                    check(call.desc.equals(desc.substring(0, desc.length() - 1) + "Z") && i.getNext().getOpcode() == Opcodes.IFNE
                        && i.getNext().getNext().getOpcode() == Opcodes.RETURN, "Device gate must run before screen, key and player handling");
                }
                hooks++;
            }
            check(hooks == 1, "Expected exactly one native device route for " + route);
        }
        for (var hook : new String[][]{
            {"MouseHandler", "cursor_generation", "lambda$setup$3", "m_91590_", "(JDD)V", "queueCursor"},
            {"MouseHandler", "grab", "grabMouse", "m_91601_", "()V", "afterGrab"},
            {"Minecraft", "gameplay_tick", "handleKeybinds", "m_91279_", "()V", "turnAllowed"}
        }) {
            var method = transform(script, production, "net/minecraft/client/" + hook[0], "route_window_" + hook[1],
                hook[2], hook[3], hook[4]);
            check(java.util.Arrays.stream(method.instructions.toArray()).anyMatch(n -> n instanceof MethodInsnNode m
                && m.owner.equals("com/nobodiiiii/nexus/ZoneInputRouter") && m.name.equals(hook[5])), "Missing device transition hook " + hook[5]);
        }
    }

    private static void verifyCloseRecovery() throws Exception {
        var use = new KeyMapping("epoch_nexus.fixture.chestUse", InputConstants.Type.MOUSE, GLFW_MOUSE_BUTTON_RIGHT, ModIdentity.ID);
        var root = Files.createTempDirectory(Path.of("."), "close-recovery-");
        try {
            for (boolean activeSpecial : new boolean[]{false, true}) for (boolean returnedFirst : new boolean[]{false, true}) {
                closeRecovery(root, use, activeSpecial, returnedFirst, GLFW_KEY_ESCAPE, 0);
                closeRecovery(root, use, activeSpecial, returnedFirst, GLFW_KEY_E, 1);
                closeRecovery(root, use, activeSpecial, returnedFirst, GLFW_KEY_R, 2);
            }
        } finally {
            List<Path> paths;
            try (var files = Files.walk(root)) {
                paths = files.sorted(java.util.Comparator.reverseOrder()).toList();
            }
            for (var path : paths) Files.delete(path);
        }
        System.out.println("PASS 双路原版右键、远槽位取物、ESC/E/改键关闭、乱序回执、原版视角与四 tick 冷却");
    }

    private static void closeRecovery(Path root, KeyMapping use, boolean activeSpecial, boolean returnedFirst,
                                      int closeKey, int releaseTiming) throws Exception {
        var gate = new ZonePlayGate();
        var devices = new ZonePlayGate.Devices<InputConstants.Key>();
        var id = new ZonePlayGate.Id(UUID.randomUUID(), 4, UUID.randomUUID());
        var binding = new ZonePlayGate.Screen(id, 5, 8);
        var right = List.of(use.getKey());
        var mouse = new MouseHandler(null);
        var cursor = new ZonePlayGate.Cursor();
        check(ZoneInputRouter.mode(false) == ZoneInputRouter.Mode.LOCAL_PLAY
            && ZoneInputRouter.mode(true) == ZoneInputRouter.Mode.REMOTE_UI, "Either authority switches only for the open peer Screen");
        check(ZoneInputRouter.bindings(List.of(use), use.getKey(), 0, 0) == 1
            && devices.event(right, true, false, gate.blocked()), "The active window handles one native use");
        ZoneHeldKeys.setDown(use, true);
        // The offscreen fixture has no Minecraft window to resolve Forge modifiers.
        ZoneNativeMining.field(KeyMapping.class, "clickCount", "f_90818_").setInt(use, 1);
        check(use.isDown() && use.consumeClick() && !use.consumeClick() && gate.begin(id), "One physical use starts one interaction");
        var inHand = new ItemStack(Items.CHEST, returnedFirst ? 64 : 2);
        var loan = new ZoneInventoryLoan(root, id.interaction(), UUID.randomUUID(), id.epoch());
        var edge = new ZonePlayGate.Edge(cursor.generation(), 1);
        loan.offer(new ZoneInventoryLoan.Inventory(inHand.getCount() + " minecraft:chest", 2), edge);
        var debited = loan.claim(edge);
        check(debited != null && loan.claim(edge) == null, "The two deliveries of one UUID open exactly one menu");

        devices.fence();
        cursor.invalidate();
        ZoneHeldKeys.clearBinding(use);
        gate.opening(binding);
        long farSample = cursor.generation();
        var received = new ZoneScreenWire.Cursor();
        var menuSlot = new ItemStack(Items.GOLD_NUGGET, 4);
        var retrieved = new AtomicInteger();
        var target = new Screen(null) {
            @Override public boolean mouseClicked(double x, double y, int button) {
                check(x == 280 && y == 22.5 && button == GLFW_MOUSE_BUTTON_LEFT, "Input reaches the far native slot");
                retrieved.addAndGet(menuSlot.getCount());
                menuSlot.setCount(0);
                return true;
            }
            @Override public boolean mouseReleased(double x, double y, int button) {
                check(button != GLFW_MOUSE_BUTTON_RIGHT, "The entering PRESS belongs to gameplay, so its RELEASE cannot change the cursor stack");
                return true;
            }
            @Override public void onClose() { gate.closing(); }
        };
        var move = new ZoneScreenWire.Event(4, 8, 1, ZoneScreenWire.Kind.MOVE, .875, .125, 0, 0, 0, 0, 0);
        var take = new ZoneScreenWire.Event(4, 8, 2, ZoneScreenWire.Kind.BUTTON, .875, .125, 0, GLFW_MOUSE_BUTTON_LEFT, 0, GLFW_PRESS, 0);
        var dropLeft = new ZoneScreenWire.Event(4, 8, 3, ZoneScreenWire.Kind.BUTTON, .875, .125, 0, GLFW_MOUSE_BUTTON_LEFT, 0, GLFW_RELEASE, 0);
        for (var event : List.of(move, take, dropLeft)) {
            check(received.accept(event, 4, 8), "One ordered turn through the target screen");
            ZoneRemoteUi.dispatch(target, 320, 180, event);
        }
        if (releaseTiming == 0) releaseChestButton(target, devices, right, received, 4);
        int scan = 19;
        var closeCode = InputConstants.getKey(closeKey, scan);
        var scanCode = InputConstants.Type.SCANCODE.getOrCreate(scan);
        var closeAliases = List.of(closeCode, scanCode);
        check(!devices.event(closeAliases, true, false, gate.blocked()), "The closing physical key remains confined to the screen");
        var closeKind = ZoneScreenWire.Kind.KEY;
        if (closeKey != GLFW_KEY_ESCAPE) {
            var inventory = new KeyMapping("nexus.fixture.inventory", closeKey == GLFW_KEY_E ? InputConstants.Type.KEYSYM
                : InputConstants.Type.SCANCODE, closeKey == GLFW_KEY_E ? closeKey : scan, ModIdentity.ID);
            check(ZoneInputRouter.bindings(List.of(inventory), closeCode, scan, 0) == 1, "Inventory close honors the native binding or scancode");
            closeKind = ZoneScreenWire.Kind.CLOSE;
        }
        var close = new ZoneScreenWire.Event(4, 8, 5, closeKind, .875, .125, 0, closeKey, scan, GLFW_PRESS, 0);
        check(received.accept(close, 4, 8), "Close stays ordered even with a skipped input sequence");
        ZoneRemoteUi.dispatch(target, 320, 180, close);
        if (releaseTiming == 1) releaseChestButton(target, devices, right, received, 6);
        check(gate.phase() == ZonePlayGate.Phase.CLOSING && !received.accept(close, 4, 8), "A repeated close after the same-revision heartbeat stays consumed");
        var receipt = new ZoneInventoryLoan.Inventory(debited.inventory().items() + ", " + retrieved.get() + " minecraft:gold_nugget", 2);
        loan.returned(receipt, true, binding.menu());
        if (returnedFirst) gate.returned(id, loan.read().menu()); else gate.closed(binding);
        check(!gate.canRelock() && !use.isDown() && !use.consumeClick(), "Missing one receipt keeps vanilla gameplay fenced");
        if (returnedFirst) gate.closed(binding); else gate.returned(id, loan.read().menu());
        check(gate.canRelock(), "Both receipts match session, epoch, UUID, menu and revision");
        check(loan.claim(edge) == null && loan.read().inventory().equals(receipt) && retrieved.get() == 4 && menuSlot.isEmpty(),
            "The closed loan stores the original chest count and the exact retrieved stack once");

        devices.fence();
        cursor.relock();
        verifyReanchoredView(mouse, cursor, farSample, activeSpecial);
        gate.baselineReady();
        for (int tick = 0; tick < 8; tick++) {
            check(!use.isDown() && !use.consumeClick() && gate.blocked() == (tick < 4), "Neither local nor target gameplay can repeat or place during recovery");
            gate.tick();
        }
        check(devices.waiting(use.getKey()) == (releaseTiming == 2) && devices.waiting(scanCode),
            "A native hardware reread cannot restore a button or a remapped key still awaiting release");
        check(!devices.event(closeAliases, false, true, false), "Physical release only removes the wait");
        if (releaseTiming == 2) check(!devices.event(right, false, true, false), "Late right-button release cannot place or reopen");
        check(devices.event(right, true, false, false), "The next gameplay use needs a new press");
    }

    private static void releaseChestButton(Screen target, ZonePlayGate.Devices<InputConstants.Key> devices, List<InputConstants.Key> right,
                                           ZoneScreenWire.Cursor received, long sequence) {
        check(!devices.event(right, false, true, true), "The physical right release clears the pre-screen wait");
        var event = new ZoneScreenWire.Event(4, 8, sequence, ZoneScreenWire.Kind.BUTTON, .875, .125,
            0, GLFW_MOUSE_BUTTON_RIGHT, 0, GLFW_RELEASE, 0);
        check(received.accept(event, 4, 8), "Release remains ordered when batched with close");
        ZoneRemoteUi.dispatch(target, 320, 180, event);
    }

    private static void verifyReanchoredView(MouseHandler mouse, ZonePlayGate.Cursor cursor, long farSample, boolean centerFirst) throws Exception {
        var player = NativeProjectileTest.allocate(LocalPlayer.class);
        player.setYRot(90);
        player.setXRot(10);
        var smoothX = (net.minecraft.util.SmoothDouble) ZoneNativeMining.field(MouseHandler.class, "smoothTurnX", "f_91514_").get(mouse);
        var smoothY = (net.minecraft.util.SmoothDouble) ZoneNativeMining.field(MouseHandler.class, "smoothTurnY", "f_91515_").get(mouse);
        smoothX.getNewDeltaValue(24, .5);
        smoothY.getNewDeltaValue(-20, .5);
        long center = cursor.generation();
        if (centerFirst) ZoneMouseBaseline.align(mouse, 800, 450);
        check(!cursor.current(farSample) && cursor.priming() && !cursor.polled(), "Old far coordinates cannot invoke turning in either arrival order");
        if (!centerFirst) ZoneMouseBaseline.align(mouse, 800, 450);
        check(cursor.polled() && !cursor.current(center) && mouse.xpos() == 800 && mouse.ypos() == 450, "Center events only supply the new baseline");
        player.turn(smoothX.getNewDeltaValue(0, .5), smoothY.getNewDeltaValue(0, .5));
        check(player.getYRot() == 90 && player.getXRot() == 10, "Native smoothing changes neither yaw nor pitch after recovery");
        var baseline = new ZoneHandoffControl.InputCursor();
        baseline.arm(4, 80);
        var fresh = new InputState(4, 81, 0, 4, 2, 0);
        for (int delivery = 0; delivery < 2; delivery++) if (baseline.accepts(fresh)) {
            player.turn(fresh.mouseX, fresh.mouseY);
            baseline.applied(fresh);
        }
        check(Math.abs(player.getYRot() - 90.6) < .00001 && Math.abs(player.getXRot() - 10.3) < .00001,
            "A new physical relative increment is applied exactly once with vanilla turn scaling");
    }

    private static void verifyCrossInteractionHooks(String script, boolean production) throws Exception {
        String[][] anchors = {
            {"net/minecraft/client/Minecraft", "cross_zone_use", "startUseItem", "m_91277_", "()V", "click"},
            {"net/minecraft/client/Minecraft", "cross_zone_attack", "startAttack", "m_202354_", "()Z", "click"},
            {"net/minecraft/client/Minecraft", "cross_zone_mining", "continueAttack", "m_91386_", "(Z)V", "continueAttack"},
            {"net/minecraft/client/MouseHandler", "zone_screen_mouse_x", "xpos", "m_91589_", "()D", "pointer"},
            {"net/minecraft/client/MouseHandler", "zone_screen_mouse_y", "ypos", "m_91594_", "()D", "pointer"},
            {"com/mojang/blaze3d/platform/InputConstants", "zone_screen_modifiers", "isKeyDown", "m_84830_", "(JI)Z", "keyState"}
        };
        for (var anchor : anchors) {
            var method = transform(script, production, anchor[0], anchor[1], anchor[2], anchor[3], anchor[4]);
            long calls = java.util.Arrays.stream(method.instructions.toArray()).filter(i -> i instanceof MethodInsnNode call
                && call.getOpcode() == Opcodes.INVOKESTATIC && call.name.equals(anchor[5])
                && (call.owner.equals("com/nobodiiiii/nexus/ZoneRemoteUi") || call.owner.equals("com/nobodiiiii/nexus/ZoneCrossInteraction"))).count();
            check(calls == 1, "Exactly one native interaction or screen hook for " + anchor[1]);
        }
    }

    private static void verifyRemoteScreenInput() {
        var calls = new java.util.ArrayList<String>();
        var target = new net.minecraft.client.gui.screens.Screen(null) {
            @Override public boolean mouseClicked(double x, double y, int button) {
                check(x == 80 && y == 90 && button == GLFW_MOUSE_BUTTON_RIGHT && ZoneRemoteUi.keyState(0, GLFW_KEY_LEFT_SHIFT) == GLFW_PRESS,
                    "Pointer and modifier match the target screen's logical coordinates");
                calls.add("click");
                return true;
            }
            @Override public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
                check(x == 160 && y == 45 && dx == 80 && dy == -45 && button == GLFW_MOUSE_BUTTON_RIGHT, "Drag delta uses target dimensions");
                calls.add("drag");
                return true;
            }
            @Override public boolean mouseReleased(double x, double y, int button) { calls.add("release"); return true; }
            @Override public boolean mouseScrolled(double x, double y, double delta) {
                check(delta == -2, "Scroll is delivered unchanged to the native screen");
                calls.add("scroll");
                return true;
            }
            @Override public boolean charTyped(char value, int mods) { calls.add(String.valueOf(value)); return true; }
            @Override public void onClose() { calls.add("close"); }
        };
        var button = com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind.BUTTON;
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 1, button, .25, .5, 0,
            GLFW_MOUSE_BUTTON_RIGHT, 0, GLFW_PRESS, GLFW_MOD_SHIFT));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 2,
            com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind.MOVE, .5, .25, 0, 0, 0, 0, 0));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 3, button, .5, .25, 0,
            GLFW_MOUSE_BUTTON_RIGHT, 0, GLFW_RELEASE, 0));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 4, button, .5, .25, 0,
            GLFW_MOUSE_BUTTON_RIGHT, 0, GLFW_RELEASE, 0));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 4,
            com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind.SCROLL, .5, .25, -2, 0, 0, 0, 0));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 5,
            com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind.CHARACTER, .5, .25, 0, '界', 0, 0, 0));
        ZoneRemoteUi.dispatch(target, 320, 180, new com.nobodiiiii.nexus.zone.ZoneScreenWire.Event(3, 5, 6,
            com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind.KEY, .5, .25, 0, GLFW_KEY_ESCAPE, 1, GLFW_PRESS, 0));
        check(calls.equals(List.of("click", "drag", "release", "scroll", "界", "close")), "Ordered callbacks and native ESC close");
        System.out.println("PASS 跨界点击与 Screen 钩子、视口坐标、Shift、拖拽、滚轮、字符和原生 ESC 关闭");
    }

    private static void verifyPhysicalRoute() {
        var walking = new KeyMapping("nexus.audit.forward", InputConstants.Type.KEYSYM, GLFW_KEY_W, "nexus.audit");
        var sprint = new KeyMapping("nexus.audit.sprint", InputConstants.Type.SCANCODE, 0x11d, "nexus.audit");
        var movement = List.of(walking, sprint);
        check(ZoneInputRouter.matchesScan(sprint, 0x11d) && !ZoneInputRouter.matchesScan(sprint, 0x11)
            && !ZoneInputRouter.matchesScan(sprint, 0) && !ZoneInputRouter.matchesScan(sprint, 0x200),
            "Reject unrelated and out-of-range scans before any native key query");
        check(!ZoneInputRouter.screenOpened(new ZonePlayGate.Screen(
            new ZonePlayGate.Id(UUID.randomUUID(), 1, UUID.randomUUID()), 1, 1)),
            "Peer cannot start an unsolicited remote screen");
        check(ZoneInputRouter.bindings(movement, walking.getKey(), 0x11, 0) == 1
            && ZoneInputRouter.bindings(movement, InputConstants.Type.KEYSYM.getOrCreate(GLFW_KEY_RIGHT_CONTROL), 0x11d, 0) == 2,
            "Keyboard event records rebound movement by its actual scancode");
        var inherited = new ZoneWindowHandoff.Held(33, List.of(0x11, 0, 0, 0, 0, 0x11d, 0));
        var window = new com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo(2, 3, 5, -10, -20, 100, 120);
        var grant = new ZoneWindowHandoff.Grant(8, 6, 1, inherited);
        var status = new ZoneWindowHandoff.Status(window, null, true, 7, 8, 6, grant,
            new BorderlessWindow.Restore(-1580, 20, 1220, 890, true));
        var roundTrip = ZoneWindowHandoff.Status.read(new com.google.gson.Gson().toJsonTree(status).getAsJsonObject());
        check(roundTrip.equals(status), "Handoff retains held movement and the pre-fullscreen window bounds");
        var geometry = new ZoneFrameWire.UiGeometry(110, 140, 110, 140, 110, 140, 110, 140, 110, 140, 1, 1, 1, 110, 140);
        var config = new ZoneFrameSync.Config(new ZoneFrameWire.RenderLayout(6, 1, 110, 140),
            new ZoneBounds(0, 1, 0, 1, -64, 320), 8, 1, geometry, 1, 0);
        check(roundTrip.ready(config) && roundTrip.granted(config), "Only a matching ready viewport and epoch can activate");
        var next = new ZoneFrameSync.Config(config.layout(), config.bounds(), 9, 0, geometry, 1, 0);
        check(!roundTrip.ready(next) && !roundTrip.granted(next), "Stale grants cannot raise the new authority");
        check(ZoneInputRouter.character(0, '界', 0), "Native text continues through the native input handler");
        System.out.println("PASS 两态输入、原生文本、改键与持键掩码、窗口交接代次围栏");
    }

    private static void verifyPreparedMotionRefresh() throws Exception {
        var warm = net.minecraft.nbt.TagParser.parseTag("{Health:20f,foodExhaustionLevel:0.1f,Motion:[0d,0d,0d],EnderItems:[]}");
        var projected = warm.copy();
        projected.putString("nativeWitness", "predecoded");
        var sealed = net.minecraft.nbt.TagParser.parseTag("{Health:20f,foodExhaustionLevel:0.2f,Motion:[0.1d,0d,0d],EnderItems:[]}");
        var refreshed = ZoneObserverSession.refreshPreparedMotion(warm, projected, sealed);
        check(refreshed.getFloat("foodExhaustionLevel") == 0.2f && refreshed.get("Motion").equals(sealed.get("Motion"))
            && refreshed.getString("nativeWitness").equals("predecoded") && projected.getFloat("foodExhaustionLevel") == 0.1f,
            "A progressing player reuses the predecoded projection with final movement and exhaustion");
        sealed.putFloat("Health", 7);
        try {
            ZoneObserverSession.refreshPreparedMotion(warm, projected, sealed);
            throw new AssertionError("Changed persistent state should require a fresh projection");
        } catch (IOException expected) {}
    }

    private static void verifyNativeSound() throws ReflectiveOperationException {
        var wire = new ZoneSoundEvent(UUID.randomUUID(), "minecraft:block.water.ambient", ZoneSoundEvent.Category.BLOCKS,
            2, -0.25, 64, 8, 0.75f, 1.25f, true);
        SoundInstance playback = ZoneNativeSound.playback(wire);
        check(playback.getLocation().toString().equals(wire.event) && playback.getSource().name().equals(wire.category.name())
            && playback.getX() == wire.x && playback.getY() == wire.y && playback.getZ() == wire.z
            && !playback.isRelative() && !playback.isLooping() && playback.getAttenuation() == SoundInstance.Attenuation.LINEAR,
            "Companion sound must remain a spatial native one-shot at the authoritative origin");

        // SoundEngine posts PlaySoundEvent while the native instance still has no resolved sample.
        SoundManager manager = NativeProjectileTest.allocate(SoundManager.class);
        var registry = SoundManager.class.getDeclaredField("registry");
        registry.setAccessible(true);
        registry.set(manager, Map.of());
        check(playback.getSound() == null && ClientAudio.relaySnapshot(manager, playback, 2) == null,
            "An unresolved water sound with no registered event must be skipped");

        var events = new WeighedSoundEvents(playback.getLocation(), null);
        registry.set(manager, Map.of(playback.getLocation(), events));
        check(ClientAudio.relaySnapshot(manager, ZoneNativeSound.playback(wire), 2) == null,
            "A registered sound event with no available sample must be skipped");

        // Forge 1.18.2 takes primitive gains, while 1.20.1 takes sampled gains.
        var constructor = Sound.class.getConstructors()[0];
        Object gain = constructor.getParameterTypes()[1] == float.class ? 1.0f : ConstantFloat.of(1);
        Sound sample = (Sound) constructor.newInstance("minecraft:liquid/water", gain, gain, 1, Sound.Type.FILE, false, false, 16);
        events.addSound(sample);
        SoundInstance freshPlayback = ZoneNativeSound.playback(wire);
        check(freshPlayback.getSound() == null, "The fixture must enter through the unresolved Forge event path");
        ZoneSoundEvent relay = ClientAudio.relaySnapshot(manager, freshPlayback, 2);
        check(freshPlayback.getSound() == sample && relay != null && relay.playerEpoch == wire.playerEpoch
            && relay.volume == wire.volume && relay.pitch == wire.pitch && relay.event.equals(wire.event),
            "The observer must resolve a native water sample before relaying its gain and pitch");
    }

    @SuppressWarnings("unchecked")
    private static AutoCloseable detachedZoneScope(ServerLevel level) throws Exception {
        // The audit runs untransformed classes and cannot acquire live resident tickets.
        var constructor = ZoneTicketManager.class.getDeclaredConstructor(ServerLevel.class, ZoneBounds.class, boolean.class, boolean.class);
        constructor.setAccessible(true);
        var manager = constructor.newInstance(level,
            new ZoneBounds(-1, 0, 0, 1, level.getMinBuildHeight(), level.getMaxBuildHeight()), false, true);
        var registry = ZoneTicketManager.class.getDeclaredField("SCOPES");
        registry.setAccessible(true);
        var scopes = (java.util.concurrent.ConcurrentMap<MinecraftServer, ZoneTicketManager>) registry.get(null);
        MinecraftServer server = level.getServer();
        check(scopes.putIfAbsent(server, manager) == null, "The detached server must start without a zone adapter");
        return () -> scopes.remove(server, manager);
    }

    private static void verifyMechanicBoundary() throws Exception {
        var level = EndDragonFightFixtureLevel.create(12);
        level.pearlFixtureServer = NativeProjectileTest.allocate(net.minecraft.client.server.IntegratedServer.class);
        ProjectileFixturePlatform.initLevel(level);
        var own = new BlockPos(0, 64, 8);
        var remote = own.west();
        var water = Blocks.WATER.defaultBlockState();
        level.projectileBlocks.put(own, water);
        level.projectileBlocks.put(remote, water);
        try (var ignored = detachedZoneScope(level)) {
            check(ZoneTicketManager.canEditTile(level, own) && !ZoneTicketManager.canEditTile(level, remote),
                "Player, block and tile edits must stop at the half-open seam");
            check(ZoneTicketManager.controlsClient(level.getServer()) && ZoneTicketManager.clientOwns(level.getServer(), own)
                && !ZoneTicketManager.clientOwns(level.getServer(), remote), "The local client uses the same seam before submitting input");
            check(ZoneTicketManager.canReadContainer(level, 0.1, 64, 8)
                && !ZoneTicketManager.canReadContainer(level, -0.1, 64, 8), "A hopper cannot look up a remote inventory");
            check(ZoneTicketManager.canReadSignal(level, own) && !ZoneTicketManager.canReadSignal(level, remote),
                "Remote power must be zero while local reads remain native");
            check(ZoneTicketManager.sealedBlock(level, remote).is(Blocks.BEDROCK)
                && ZoneTicketManager.isolatedBlock(level, remote).isAir()
                && ZoneTicketManager.sealedFluid(level, remote).isEmpty(), "Mechanics must see a sealed seam");
            check(ZoneTicketManager.sealedBlock(level, own) == water && ZoneTicketManager.sealedFluid(level, own) == level.getFluidState(own)
                && level.getBlockState(remote) == water, "Collision, lighting and culling still see the actual mirror");
        }
        check(ZoneTicketManager.sealedBlock(level, remote) == water, "Ordinary worlds retain native fluid reads");
    }

    private static void verifyLightBoundary() throws Exception {
        byte[] source = new byte[4096];
        int offset = 7 * 256 + 10 * 16 + 6;
        source[offset] = (byte) 0xF1;
        source[offset + 1] = (byte) 0x29;
        ChunkSnapshot snapshot = new ChunkSnapshot();
        snapshot.chunkX = -2;
        snapshot.chunkZ = -1;
        snapshot.y0 = -64;
        snapshot.sizeY = 32;
        snapshot.portalLight = Map.of("1", Base64.getEncoder().encodeToString(source));
        var observed = new java.util.EnumMap<LightLayer, Integer>(LightLayer.class);
        ZoneLightBoundary.seed(snapshot, true, (layer, position, data) -> {
            check(position.equals(SectionPos.of(-2, -3, -1)), "Mirrored light must keep the signed section coordinate");
            observed.put(layer, (data.get(6, 7, 10) << 4) | data.get(7, 7, 10));
        });
        check(observed.get(LightLayer.SKY) == 0xF2 && observed.get(LightLayer.BLOCK) == 0x19,
            "Authoritative sky and block light must retain both native nibble positions");
        observed.clear();
        ZoneLightBoundary.seed(snapshot, false, (layer, position, data) -> observed.put(layer, data.get(6, 7, 10)));
        check(observed.equals(Map.of(LightLayer.BLOCK, 1)), "Dimensions without skylight receive only block light");
    }

    private static void verifyMirrorSignalReads(String script, String mapping, boolean production) throws Exception {
        String location = "net/minecraft/world/level/";
        String position = "Lnet/minecraft/core/BlockPos;";
        String directional = "(" + position + "Lnet/minecraft/core/Direction;)I";
        boolean signalGetter = mapping.contains(location + "SignalGetter ");
        String host = location + (signalGetter ? "SignalGetter" : "Level");
        verifyMirrorReader(script, mapping, production, host, "weak", "getSignal", signalGetter ? "m_277185_" : "m_46681_",
            directional);
        verifyMirrorReader(script, mapping, production, signalGetter ? host : location + "LevelReader", "direct", "getDirectSignal",
            signalGetter ? "m_277075_" : "m_46852_", directional);
        verifyMirrorReader(script, mapping, production, location + "block/state/BlockBehaviour$BlockStateBase",
            "analog", "getAnalogOutputSignal", "m_60674_", "(L" + location + "Level;" + position + ")I");
    }

    private static void verifyMirrorReader(String script, String mapping, boolean production, String owner, String key,
                                           String name, String srg, String descriptor) throws Exception {
        check(mapping.contains("\t" + name + " " + descriptor + " " + srg), "Mirror read mapping changed: " + name);
        MethodNode method = transform(script, production, owner, "read_zone_mirror_" + key + "_signal", name, srg, descriptor);
        int reads = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(HOOK) && call.name.equals("canReadSignal")) {
                var branch = call.getNext();
                check(branch.getOpcode() == Opcodes.IFNE && branch.getNext().getOpcode() == Opcodes.ICONST_0
                    && branch.getNext().getNext().getOpcode() == Opcodes.IRETURN,
                    "Remote reads return zero before evaluating native redstone");
                reads++;
            }
        }
        check(reads == 1, "Expected one mirror reader before the original method");
    }

    private static void verifyBoundaryStructures() throws Exception {
        RegistryAudit.bootstrap();
        var single = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        var left = single.setValue(ChestBlock.TYPE, ChestType.LEFT);
        check(ZoneColumnTransition.connects(left, Direction.EAST) && !ZoneColumnTransition.connects(left, Direction.WEST)
            && !ZoneColumnTransition.connects(single, Direction.EAST), "Only the actual joint of a double chest spans a boundary");
        var bed = Blocks.WHITE_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.WEST);
        check(ZoneColumnTransition.connects(bed.setValue(BedBlock.PART, BedPart.FOOT), Direction.WEST)
            && ZoneColumnTransition.connects(bed.setValue(BedBlock.PART, BedPart.HEAD), Direction.EAST), "Bed halves must agree on their attachment");
        var piston = Blocks.PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.SOUTH);
        check(!ZoneColumnTransition.connects(piston, Direction.SOUTH)
            && ZoneColumnTransition.connects(piston.setValue(PistonBaseBlock.EXTENDED, true), Direction.SOUTH)
            && ZoneColumnTransition.connects(Blocks.MOVING_PISTON.defaultBlockState(), Direction.EAST), "Live piston state crossing the boundary must be rejected");
        Predicate<BlockPos> writable = pos -> pos.getX() < 0;
        var seam = new BlockPos(-1, 64, 0);
        check(ZoneStructureFence.rejectShape(writable, seam, left)
            && !ZoneStructureFence.rejectShape(writable, seam, single)
            && !ZoneStructureFence.rejectShape(writable, seam.west(), left), "Cross-scope double chest must be rejected without blocking local chests");
        check(ZoneStructureFence.touchesMirror(writable, Direction.EAST, List.of(seam), List.of())
            && ZoneStructureFence.touchesMirror(writable, Direction.WEST, List.of(seam.east()), List.of())
            && ZoneStructureFence.touchesMirror(writable, Direction.UP, List.of(seam.west()), List.of(seam.east()))
            && !ZoneStructureFence.touchesMirror(writable, Direction.WEST, List.of(seam), List.of()),
            "Extend, retract and broken cells must all remain within one scope");
    }

    private static void verifyFrameAbi() {
        var packet = new ZoneCameraMath.CameraFramePacket(3, new ZoneCameraMath.Vec3(0, 64, 0), 90, 5, 0, 70, 0.1f, 512,
            1280, 720, 0.25f, 7, 4, 8, new ZoneBounds(-1, 0, 0, 1, -64, 320));
        var stamp = new com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp(packet);
        check(stamp.cameraSampleId() == 3 && stamp.resourceEpoch() == 4 && stamp.borderRevision() == 8
            && stamp.playerEpoch() == 7 && stamp.width() == 1280 && stamp.height() == 720, "Shared frame stamp mismatch");
        check(new com.nobodiiiii.nexus.zone.ZoneFrameWire.Area(0, 0, 4, 4).bytes(3) == 192, "Scissor frame budget mismatch");
    }

    private static void verifyProjection(String script, String mapping, boolean production) throws Exception {
        String renderer = "net/minecraft/client/renderer/GameRenderer";
        String world = "(FJLcom/mojang/blaze3d/vertex/PoseStack;)V";
        boolean joml = mapping.contains("\tresetProjectionMatrix (Lorg/joml/Matrix4f;)V m_252879_");
        String matrix = joml ? "Lorg/joml/Matrix4f;" : "Lcom/mojang/math/Matrix4f;";
        String reset = joml ? "m_252879_" : "m_109111_";
        check(mapping.contains("\trenderLevel " + world + " m_109089_")
            && mapping.contains("\tresetProjectionMatrix (" + matrix + ")V " + reset)
            && mapping.contains("\tsetPosition (DDD)V m_90584_"), "Native camera mapping changed");
        MethodNode method = transform(script, production, renderer, "share_zone_world_projection", "renderLevel", "m_109089_", world,
            "resetProjectionMatrix", reset, "renderItemInHand", "m_109120_", "prepareCullFrustum", joml ? "m_253210_" : "m_172961_");
        int count = 0;
        int hands = 0;
        int frusta = 0;
        boolean cameraEvent = false, bobbed = false;
        int drawnProjection = -1;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("net/minecraftforge/client/ForgeHooksClient") && call.name.equals("onCameraSetup"))
                cameraEvent = true;
            if (call.owner.equals(renderer) && (call.name.equals("bobView") || call.name.equals("m_109138_"))) bobbed = true;
            if (call.owner.equals("net/minecraft/client/renderer/LevelRenderer")
                && call.name.equals(production ? (joml ? "m_253210_" : "m_172961_") : "prepareCullFrustum")) {
                check(cameraEvent && bobbed && instruction.getPrevious() instanceof MethodInsnNode projection
                    && projection.name.equals("projection") && projection.getPrevious() instanceof MethodInsnNode align
                    && align.name.equals("align") && align.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode load
                    && load.var == drawnProjection, "Sample the bobbed draw projection after the camera event and before both frusta");
                frusta++;
            }
            if (!call.owner.equals(renderer)) continue;
            if (call.name.equals(production ? reset : "resetProjectionMatrix")) {
                check(instruction.getPrevious() instanceof MethodInsnNode hook && hook.owner.equals("com/nobodiiiii/nexus/ZoneNativeCamera")
                    && hook.name.equals("projection") && hook.desc.equals("(" + matrix + ")" + matrix), "World projection can bypass the shared camera");
                drawnProjection = ((org.objectweb.asm.tree.VarInsnNode) instruction.getPrevious().getPrevious()).var;
                count++;
            }
            if (call.name.equals(production ? "m_109120_" : "renderItemInHand")) {
                check(!renderHook(instruction.getPrevious(), "beginHand") && !renderHook(instruction.getNext(), "endHand"),
                    "First-person hands draw directly in both active clients");
                hands++;
            }
        }
        check(count == 1 && hands == 1 && frusta == 1, "Expected one world projection, shared frustum and one native hand");
    }

    private static void verifyOverlay(String script, String mapping, boolean production) throws Exception {
        String renderer = "net/minecraft/client/renderer/GameRenderer";
        String matrix = mapping.contains("\tresetProjectionMatrix (Lorg/joml/Matrix4f;)V m_252879_")
            ? "Lorg/joml/Matrix4f;" : "Lcom/mojang/math/Matrix4f;";
        String level = "(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;L" + renderer
            + ";Lnet/minecraft/client/renderer/LightTexture;" + matrix + ")V";
        check(mapping.contains("\trender (FJZ)V m_109093_") && mapping.contains("\trenderLevel " + level + " m_109599_"),
            "Native overlay or level render mapping changed");
        var screen = transform(script, production, renderer, "collect_remote_screen", "render", "m_109093_", "(FJZ)V");
        int begins = 0;
        for (var instruction : screen.instructions) {
            if (presenterHook(instruction, "beginScreen")) {
                check(instruction.getNext() instanceof MethodInsnNode clear
                    && (clear.name.equals("clear") || clear.name.equals("m_69421_")) && clear.desc.equals("(IZ)V"),
                    "Overlay collection must precede the native GUI depth clear");
                begins++;
            }
            if (instruction.getOpcode() == Opcodes.RETURN)
                check(presenterHook(instruction.getPrevious(), "endScreen"), "Native overlay must restore or publish on every return");
        }
        check(begins == 1, "Expected one overlay capture per render");
        String clouds = matrix.startsWith("Lorg/") ? "m_253054_" : "m_172954_";
        check(mapping.contains("\trenderClouds (Lcom/mojang/blaze3d/vertex/PoseStack;" + matrix + "FDDD)V " + clouds)
            && mapping.contains("\trenderSnowAndRain (Lnet/minecraft/client/renderer/LightTexture;FDDD)V m_109703_"),
            "Native background mapping changed");
        String levelRenderer = "net/minecraft/client/renderer/LevelRenderer";
        var world = transform(script, production, levelRenderer, "capture_zone_world", "renderLevel", "m_109599_", level,
            "renderClouds", clouds, "renderSnowAndRain", "m_109703_", "setupRender", "m_194338_",
            "isChunkCompiled", "m_202430_", "render", "m_112267_");
        var actors = transform(script, production, levelRenderer, "scope_zone_entities", "renderEntity", "m_109517_",
            "(Lnet/minecraft/world/entity/Entity;DDDFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;)V");
        check(renderHook(actors.instructions.getFirst().getNext(), "drawActor"), "Native entities must use the same scope as terrain");
        var gate = world.instructions.getFirst();
        check(renderHook(gate, "beginNativeWorld") && gate.getNext().getOpcode() == Opcodes.IFNE
            && gate.getNext().getNext().getOpcode() == Opcodes.RETURN,
            "A special world outside the view can bypass native level rendering");
        var grid = transform(script, production, "net/minecraft/client/renderer/LevelRenderer", "center_zone_view_area",
            "setupRender", "m_194338_", "(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;ZZ)V");
        int axes = 0;
        for (var node : grid.instructions) if (renderHook(node, "viewAreaCoordinate")) {
            var index = node.getPrevious();
            check(index.getOpcode() == Opcodes.ICONST_0 + axes && index.getPrevious() instanceof MethodInsnNode coordinate
                && coordinate.owner.equals("net/minecraft/client/player/LocalPlayer"), "Unexpected view-area coordinate source");
            axes++;
        }
        check(axes == 3, "All native grid coordinates must follow the render camera");
        int entityPasses = 0, effects = 0, visibility = 0, actorSections = 0, blockActors = 0;
        boolean compiled = false;
        for (var instruction : world.instructions) {
            check(!(instruction instanceof org.objectweb.asm.tree.VarInsnNode store && store.var == 2
                && store.getOpcode() == Opcodes.FSTORE), "Peer phase overwrote the native level partial tick");
            if (instruction instanceof MethodInsnNode call && call.desc.startsWith("(Lnet/minecraft/world/entity/Entity;DDDF")) {
                check(call.getPrevious().getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode pose
                    && pose.var == 1 && pose.getOpcode() == Opcodes.ALOAD
                    && pose.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode partial
                    && partial.var == 2 && partial.getOpcode() == Opcodes.FLOAD,
                    "Entity renderer must receive the aligned world pose and native partial tick");
                entityPasses++;
            }
            if (renderHook(instruction, "retainSpecialSections")) {
                check(instruction.getPrevious().getPrevious() instanceof MethodInsnNode setup
                    && setup.name.equals(production ? "m_194338_" : "setupRender"),
                    "Compiled sections must be retained after native cave culling");
                visibility++;
            }
            if (renderHook(instruction, "actorSectionVisible")) actorSections++;
            if (renderHook(instruction, "drawBlockActor")) blockActors++;
            if (instruction instanceof MethodInsnNode call && call.desc.equals("(Lnet/minecraft/client/Camera;)V")
                && (call.name.equals("compileChunks") || call.name.equals("m_194370_"))) {
                check(visibility == 1, "Retained sections must be in the native compile queue");
                compiled = true;
            }
            if (instruction instanceof MethodInsnNode call && (call.name.equals("renderChunkLayer") || call.name.equals("m_172993_")))
                check(compiled, "Native draw must follow compilation and uploads");
            if (instruction instanceof MethodInsnNode call && (call.name.equals(production ? clouds : "renderClouds")
                || call.name.equals(production ? "m_109703_" : "renderSnowAndRain"))) {
                check(renderHook(instruction.getPrevious(), "beforeBackgroundEffects")
                    && !renderHook(instruction.getNext(), "endBackgroundEffect"),
                    "Native clouds and weather draw once after the merged world depth is ready");
                effects++;
            }
            if (instruction.getOpcode() == Opcodes.RETURN && instruction.getPrevious().getOpcode() != Opcodes.IFNE) {
                var finish = instruction.getPrevious();
                check(renderHook(finish, "endNativeWorld")
                    && finish.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode camera && camera.var == 6 && camera.getOpcode() == Opcodes.ALOAD
                    && camera.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode partial && partial.var == 2 && partial.getOpcode() == Opcodes.FLOAD
                    && partial.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode pose && pose.var == 1 && pose.getOpcode() == Opcodes.ALOAD,
                    "Native world finish must restore clipping and give the local border the original world pose and camera");
            }
        }
        check(entityPasses == 1 && effects == 4 && visibility == 1 && compiled && actorSections == 1 && blockActors == 2,
            "Native entity interpolation, resident actors, both tile passes, retained sections and weather must be connected");
    }

    private static void verifySpawnGate(String script, boolean production) throws Exception {
        var method = transform(script, production, "net/minecraft/server/MinecraftServer", "limit_zone_spawn_preload",
            "prepareLevels", "m_129940_", "(Lnet/minecraft/server/level/progress/ChunkProgressListener;)V");
        int read = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("com/nobodiiiii/nexus/StreamingWorld")
                && call.name.equals("spawnReady")) {
                check(call.desc.equals("(IILnet/minecraft/server/MinecraftServer;)Z")
                    && instruction.getPrevious() instanceof org.objectweb.asm.tree.VarInsnNode load
                    && load.getOpcode() == Opcodes.ALOAD && load.var == 0, "Spawn polling must query the actual opening server");
                read++;
            }
        }
        check(read == 1, "Expected one native spawn poll");
        String descriptor = "(IILnet/minecraft/server/MinecraftServer;)Z";
        var adapter = nativeMethod("com/nobodiiiii/nexus/StreamingWorld", null, "spawnReady", descriptor);
        check(java.util.Arrays.stream(adapter.instructions.toArray()).anyMatch(n -> n instanceof MethodInsnNode call
            && call.owner.equals(HOOK) && call.name.equals("spawnReady")), "Both adapters must route spawn preload by projection type");
        var gate = nativeMethod(HOOK, null, "spawnReady", descriptor);
        var calls = java.util.Arrays.stream(gate.instructions.toArray()).filter(MethodInsnNode.class::isInstance)
            .map(MethodInsnNode.class::cast).map(call -> call.owner + "." + call.name).toList();
        check(calls.contains("com/nobodiiiii/nexus/box/BlockBoxWorldStore$Session.nativeReady") && calls.contains(HOOK + ".residentsReady")
            && calls.contains("com/nobodiiiii/nexus/bridge/WorldAccess.abortSpawnWait"), "Box and column tickets have independent, cancellable spawn checks");
        check(StreamingWorld.spawnReady(441, 441, null) && !StreamingWorld.spawnReady(0, 441, null), "Ordinary saves still require vanilla preload");
        String store = "com/nobodiiiii/nexus/box/BlockBoxWorldStore";
        var loaded = nativeMethod(store, null, "chunkLoaded", "(L" + LEVEL + ";L" + CHUNK + ";)V");
        check(hookCount(loaded, store + "$LoadedColumns", "mark") == 1
            && java.util.Arrays.stream(loaded.instructions.toArray()).noneMatch(n -> n instanceof MethodInsnNode call
                && (call.name.equals("execute") || call.owner.equals(LEVEL) || call.owner.equals("com/nobodiiiii/nexus/box/BlockBoxProxySync"))),
            "ChunkEvent.Load must never synchronously re-enter the level or rewrite a saved proxy");
        var tick = nativeMethod(store + "$Session", null, "tick", "()V");
        check(hookCount(tick, store + "$LoadedColumns", "drain") == 1, "Only the server tick reconciles loaded columns");
    }

    private static void verifyLanGuard(String script, boolean production) throws Exception {
        var method = transform(script, production, "net/minecraft/client/server/IntegratedServer", "guard_zone_lan_publication",
            "publishServer", "m_7386_", "(Lnet/minecraft/world/level/GameType;ZI)Z");
        int calls = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("com/nobodiiiii/nexus/StreamingWorld")
                && call.name.equals("canOpenLan")) {
                check(call.desc.equals("(Lnet/minecraft/server/MinecraftServer;)Z"), "LAN admission descriptor");
                calls++;
            }
        }
        check(calls == 1, "Native LAN publication guard");
        new Analyzer<>(new BasicVerifier()).analyze("net/minecraft/client/server/IntegratedServer", method);
    }

    private static void verifyMechanicHooks(String script, boolean production) throws Exception {
        var engine = new NashornScriptEngineFactory().getScriptEngine(name -> name.startsWith("org.objectweb.asm."));
        engine.eval(script.replace("var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');",
            "var ASMAPI = {mapMethod:function(name){return name;},log:function(){}};"));
        var classes = Map.of(
            "fluid", "material/FlowingFluid", "blast", "Explosion", "wire", "block/RedStoneWireBlock",
            "piston", "block/piston/PistonStructureResolver", "chest", "block/ChestBlock");
        String srg = production ? System.getProperty("nexus.audit.nativeSrg") : null;
        for (var mechanic : classes.entrySet()) {
            String resource = "net/minecraft/world/level/" + mechanic.getValue() + ".class";
            ClassNode type = new ClassNode();
            try (var archive = srg == null ? null : new ZipFile(srg);
                 var input = archive == null ? ZoneTickGateTest.class.getClassLoader().getResourceAsStream(resource)
                     : archive.getInputStream(archive.getEntry(resource))) {
                new ClassReader(input).accept(type, 0);
            }
            engine.put("type", type);
            engine.eval("initializeCoreMod().isolate_zone_" + mechanic.getKey() + ".transformer(type)");
            int replacements = 0;
            for (MethodNode method : type.methods) {
                boolean changed = false;
                for (var instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call && call.owner.equals(HOOK)) {
                        check(call.getOpcode() == Opcodes.INVOKESTATIC && call.desc.startsWith("(Lnet/minecraft/world/level/BlockGetter;"),
                            "Mechanical lookups must preserve the original operand stack");
                        changed = true;
                        replacements++;
                    }
                }
                if (changed) new Analyzer<>(new BasicVerifier()).analyze(type.name, method);
            }
            check(replacements > 0, "Missing native seam reads in " + resource);
        }
    }

    private static void verifyOverlayGlBridge(String script, boolean production) throws Exception {
        String owner = "com/mojang/blaze3d/platform/GlStateManager";
        String srg = production ? System.getProperty("nexus.audit.nativeSrg") : null;
        ClassNode type = new ClassNode();
        try (var archive = srg == null ? null : new ZipFile(srg);
             var input = archive == null ? ZoneTickGateTest.class.getClassLoader().getResourceAsStream(owner + ".class")
                 : archive.getInputStream(archive.getEntry(owner + ".class"))) {
            new ClassReader(input).accept(type, 0);
        }
        var engine = new NashornScriptEngineFactory().getScriptEngine(name -> name.startsWith("org.objectweb.asm."));
        engine.eval(script.replace("var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');",
            "var ASMAPI = {mapMethod:function(name){return name;},log:function(){}};"));
        engine.put("type", type);
        engine.eval("initializeCoreMod().zone_overlay_gl_state.transformer(type)");
        var remaining = new java.util.HashMap<>(Map.of("blendFunc", "(II)V", "blendFuncSeparate", "(IIII)V", "bindFramebuffer", "(II)V"));
        for (MethodNode method : type.methods) {
            for (var instruction : method.instructions) {
                if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals("com/nobodiiiii/nexus/ZoneOverlayPass")) continue;
                check(call.getOpcode() == Opcodes.INVOKESTATIC && call.desc.equals(remaining.remove(call.name)),
                    "Screen GL bridge must replace only its three native calls with unchanged descriptors");
                new Analyzer<>(new BasicVerifier()).analyze(type.name, method);
            }
        }
        check(remaining.isEmpty(), "Remote Screen blending and framebuffer writes must use the scoped bridge");
    }

    private static boolean presenterHook(org.objectweb.asm.tree.AbstractInsnNode instruction, String name) {
        return instruction instanceof MethodInsnNode call && call.owner.equals("com/nobodiiiii/nexus/ZoneFramePresenter") && call.name.equals(name);
    }

    private static boolean renderHook(org.objectweb.asm.tree.AbstractInsnNode instruction, String name) {
        return instruction instanceof MethodInsnNode call && call.owner.equals("com/nobodiiiii/nexus/ZoneRenderCapture") && call.name.equals(name);
    }

    private static void verifyTerrainDraw(String script, String mapping, boolean production) throws Exception {
        boolean joml = mapping.contains("\tresetProjectionMatrix (Lorg/joml/Matrix4f;)V m_252879_");
        String matrix = joml ? "Lorg/joml/Matrix4f;" : "Lcom/mojang/math/Matrix4f;";
        String layer = "Lnet/minecraft/client/renderer/RenderType;";
        String desc = "(" + layer + "Lcom/mojang/blaze3d/vertex/PoseStack;DDD" + matrix + ")V";
        String draw = joml ? "draw" : "drawChunkLayer", drawSrg = joml ? "m_166882_" : "m_166887_";
        check(mapping.contains("\trenderChunkLayer " + desc + " m_172993_")
            && mapping.contains("\t" + draw + " ()V " + drawSrg)
            && mapping.contains("\tgetOrigin ()Lnet/minecraft/core/BlockPos; m_112839_"), "Native terrain draw mapping changed");
        MethodNode method = transform(script, production, "net/minecraft/client/renderer/LevelRenderer", "filter_zone_terrain_draw",
            "renderChunkLayer", "m_172993_", desc, "getOrigin", "m_112839_", draw, drawSrg);
        int wrapped = 0, capture = 0, stage = 0;
        MethodInsnNode guard = null;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            check(!call.owner.equals("com/mojang/blaze3d/vertex/VertexBuffer") || !call.name.equals(production ? drawSrg : draw),
                "Native terrain draw can bypass clipping");
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneTerrainDraw") && call.name.equals("draw")) wrapped++;
            if (renderHook(call, "beforeLayer") && call.desc.equals("(" + layer + ")V")) capture++;
            if (call.owner.equals("net/minecraftforge/client/ForgeHooksClient") && call.name.equals("dispatchRenderStage")) stage++;
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneTerrainDraw") && call.name.equals("skipChunk")) {
                check(guard == null, "Expected a single terrain filter before per-chunk GL state");
                guard = call;
            }
            if (call.owner.equals("com/mojang/blaze3d/shaders/Uniform") && call.desc.equals("()V"))
                check(guard != null, "Terrain filter must precede the chunk uniform upload");
        }
        check(wrapped == 1 && capture == 1 && stage == 1,
            "One native section pass, one capture hook and one Forge stage notification");
        var test = guard == null ? null : guard.getNext();
        while (test != null && test.getOpcode() < 0) test = test.getNext();
        var jump = test == null ? null : test.getNext();
        while (jump != null && jump.getOpcode() < 0) jump = jump.getNext();
        check(test != null && (test.getOpcode() == Opcodes.IFNE
            || test.getOpcode() == Opcodes.IFEQ && jump != null && jump.getOpcode() == Opcodes.GOTO),
            "Skipped sections must use the native empty-section branch");
        new Analyzer<>(new BasicVerifier()).analyze("net/minecraft/client/renderer/LevelRenderer", method);
        var box = new ZoneBounds(-1, 0, 0, 1, -64, 320);
        var inside = new net.minecraft.core.BlockPos(-16, -64, 0);
        var edge = new net.minecraft.core.BlockPos(0, 304, 0);
        var height = new net.minecraft.core.BlockPos(-16, 320, 0);
        check(ZoneRenderCapture.draws(box, true, inside) && !ZoneRenderCapture.draws(box, false, inside)
            && ZoneRenderCapture.draws(box, false, edge) && !ZoneRenderCapture.draws(box, true, edge)
            && ZoneRenderCapture.draws(box, false, height) && !ZoneRenderCapture.draws(box, true, height),
            "Section clipping must be complementary at negative and half-open boundaries");
    }

    private static void verifyLocalClock() throws Exception {
        var probe = NativeProjectileTest.allocate(ZoneEntityDispatchProbe.class);
        var renderer = NativeProjectileTest.allocate(net.minecraft.client.renderer.LevelRenderer.class);
        var dispatcher = renderer.getClass().getDeclaredField("entityRenderDispatcher");
        dispatcher.setAccessible(true);
        dispatcher.set(renderer, probe);
        var pose = new com.mojang.blaze3d.vertex.PoseStack();
        var draw = renderer.getClass().getDeclaredMethod("renderEntity", Entity.class, double.class, double.class,
            double.class, float.class, pose.getClass(), net.minecraft.client.renderer.MultiBufferSource.class);
        draw.setAccessible(true);
        var entity = NativeProjectileTest.allocate(net.minecraft.world.entity.decoration.ArmorStand.class);
        var position = Entity.class.getDeclaredField("position");
        position.setAccessible(true);

        int oldReversals = 0;
        double lastOld = -1, lastFixed = -1;
        for (int ms = 0; ms < 500; ms += 2) {
            int tick = ms / 50;
            entity.xOld = tick;
            position.set(entity, new Vec3(tick + 1, 0, 0));
            float nativeTime = ms % 50 / 50f, peerTime = (ms + 21) % 50 / 50f;
            double eye = .003 * ms;
            draw.invoke(renderer, entity, eye, 0d, 0d, peerTime, pose, null);
            if (probe.x < lastOld) oldReversals++;
            lastOld = probe.x;
            draw.invoke(renderer, entity, eye, 0d, 0d, nativeTime, pose, null);
            check(probe.x > lastFixed && Math.abs(probe.x - .017 * ms) < 1e-6 && probe.pose == pose,
                "Moving entity and shared camera lost their relative velocity or native view");
            lastFixed = probe.x;
        }
        check(oldReversals == 10, "Phase-offset fixture failed to reproduce ten backwards steps");
        System.out.println("PASS 原生 renderEntity 双时钟错相 21 ms、移动相机，旧插值倒退 10 次，原生插值倒退 0 次");
    }

    private static void verifySectionInputs() throws Exception {
        String srg = System.getProperty("nexus.audit.nativeSrg", System.getProperty("nexus.audit.particleSrg"));
        String clientLevel = "net/minecraft/client/multiplayer/ClientLevel";
        String renderChunk = "net/minecraft/client/renderer/chunk/ChunkRenderDispatcher$RenderChunk";
        for (String jar : new String[]{null, srg}) {
            var presence = nativeMethod(clientLevel, jar, jar == null ? "hasChunk" : "m_7232_", "(II)Z");
            var opcodes = java.util.Arrays.stream(presence.instructions.toArray()).mapToInt(node -> node.getOpcode())
                .filter(op -> op >= 0).toArray();
            check(java.util.Arrays.equals(opcodes, new int[]{Opcodes.ICONST_1, Opcodes.IRETURN}),
                "ClientLevel.hasChunk cannot witness a resident mesh input");
            var distance = nativeMethod(renderChunk, jar, jar == null ? "getDistToPlayerSqr" : "m_112832_", "()D");
            long cameraReads = java.util.Arrays.stream(distance.instructions.toArray())
                .filter(node -> node instanceof MethodInsnNode call && call.owner.equals("net/minecraft/client/Camera")
                    && call.desc.equals("()Lnet/minecraft/world/phys/Vec3;")).count();
            check(cameraReads == 3, "Native mesh distance must use the sampled camera even when the observer entity is far away");
        }
        var cacheCheck = nativeMethod("com/nobodiiiii/nexus/ZoneSectionVisibility", null, "meshColumns",
            "(Lnet/minecraft/client/multiplayer/ClientLevel;II)[Lnet/minecraft/world/level/chunk/LevelChunk;");
        check(java.util.Arrays.stream(cacheCheck.instructions.toArray()).anyMatch(node -> node instanceof MethodInsnNode call
            && call.owner.equals("net/minecraft/client/multiplayer/ClientChunkCache") && call.name.equals("getChunk")
            && call.getPrevious().getOpcode() == Opcodes.ICONST_0), "Terrain readiness must reject the native empty placeholder");
        var capture = nativeMethod("com/nobodiiiii/nexus/ZoneRenderCapture", null, "beforeLayer", "(Lnet/minecraft/client/renderer/RenderType;)V");
        int readiness = -1, actorFlush = -1, depth = -1, earlyDepth = -1, resolved = -1, transparency = -1;
        for (var node : capture.instructions) {
            if (!(node instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneSectionVisibility") && call.name.equals("ready")) readiness = capture.instructions.indexOf(node);
            if (call.owner.equals("net/minecraft/client/renderer/MultiBufferSource$BufferSource") && call.name.equals("endBatch"))
                actorFlush = capture.instructions.indexOf(node);
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneOpaquePass") && call.name.equals("capture")) depth = capture.instructions.indexOf(node);
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneDepthExchange") && call.name.equals("exchange"))
                earlyDepth = capture.instructions.indexOf(node);
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneMainComposite") && call.name.equals("resolve"))
                resolved = capture.instructions.indexOf(node);
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneTranslucentPass") && call.name.equals("begin"))
                transparency = capture.instructions.indexOf(node);
        }
        check(readiness >= 0 && readiness < actorFlush && actorFlush < depth && depth < earlyDepth
                && earlyDepth < resolved && resolved < transparency,
            "Resolve the ready scene's depth before any native transparency is captured");
        for (int index = earlyDepth; index < transparency; index++)
            check(capture.instructions.get(index).getOpcode() != Opcodes.RETURN, "A missing early depth slot cannot abort scene capture");
        var finish = nativeMethod("com/nobodiiiii/nexus/ZoneRenderCapture", null, "finishFrame", "()V");
        check(java.util.Arrays.stream(finish.instructions.toArray()).noneMatch(node -> node instanceof org.objectweb.asm.tree.FieldInsnNode field
            && field.name.equals("sectionsReady")), "One cold mesh cannot reject an otherwise usable scene");
        check(hookCount(finish, "com/nobodiiiii/nexus/ZoneFramePublisher", "publish") == 1
            && hookCount(finish, "com/nobodiiiii/nexus/ZoneDepthExchange", "exchange") == 0,
            "Final capture publishes one atomic scene independently of the early depth lane");
        System.out.println("PASS 原生相机距离、真实区块缓存与不透明捕获顺序");
    }

    private static void verifyParticleDraw(String script, String mapping, boolean production) throws Exception {
        String engine = "net/minecraft/client/particle/ParticleEngine";
        String owner = "com/nobodiiiii/nexus/ZoneParticleDraw";
        String birth = "(Lnet/minecraft/client/particle/Particle;)V";
        String render = "(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;"
            + "Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V";
        check(mapping.contains("\tadd " + birth + " m_107344_") && mapping.contains(";F)V m_5744_")
            && mapping.contains("\tend (Lcom/mojang/blaze3d/vertex/Tesselator;)V m_6294_"), "Native particle method mappings changed");
        var add = transform(script, production, engine, "record_zone_particle_origin", "add", "m_107344_", birth);
        check(add.instructions.getFirst().getNext() instanceof MethodInsnNode born && born.owner.equals(owner) && born.name.equals("born"),
            "Particle birth must be recorded before any native movement");
        var draw = transform(script, production, engine, "partition_zone_particle_render", "render", "render", render,
            "render", "m_5744_", "end", "m_6294_");
        int partition = 0, scoped = 0;
        for (var entry : draw.instructions) if (entry instanceof MethodInsnNode call) {
            check(!call.owner.equals("net/minecraft/client/particle/Particle") || !call.name.equals(production ? "m_5744_" : "render"),
                "Particle render bypasses the source authority gate");
            if (call.owner.equals(owner) && call.name.equals("render")) partition++;
            if (call.owner.equals(owner) && call.name.equals("finish")) scoped++;
        }
        check(partition == 1 && scoped == 1, "Every native particle draw must pass the gate and use the scoped native batch flush");
        if (mapping.contains("\tresetProjectionMatrix (Lorg/joml/Matrix4f;)V m_252879_")) {
            var batch = transform(script, production, "com/mojang/blaze3d/vertex/VertexBuffer", "capture_zone_particle_batch", "draw", "m_166882_", "()V");
            verifyParticleBatch(batch, "elements", "drawElements");
        } else {
            String buffer = "com/mojang/blaze3d/vertex/BufferUploader";
            String desc = "(Ljava/nio/ByteBuffer;Lcom/mojang/blaze3d/vertex/VertexFormat$Mode;Lcom/mojang/blaze3d/vertex/VertexFormat;"
                + "ILcom/mojang/blaze3d/vertex/VertexFormat$IndexType;IZ)V";
            check(mapping.contains("\t_end " + desc + " m_166838_") && mapping.contains("\t_drawElements (IIIJ)V m_157053_"),
                "Native particle buffer mapping changed");
            var batch = transform(script, production, buffer, "capture_zone_particle_batch", "_end", "m_166838_", desc, "_drawElements", "m_157053_");
            String nativeName = production ? "m_157053_" : "_drawElements";
            verifyParticleBatch(batch, "indexed", nativeName);
            var immediate = transform(script, production, buffer, "capture_zone_particle_immediate_batch", "_endInternal", "m_166847_",
                "(Lcom/mojang/blaze3d/vertex/BufferBuilder;)V", "_drawElements", "m_157053_");
            verifyParticleBatch(immediate, "indexed", nativeName);
        }
    }

    private static void verifyParticleBatch(MethodNode method, String wrapper, String nativeName) {
        int count = 0;
        for (var entry : method.instructions) if (entry instanceof MethodInsnNode call) {
            check(!call.name.equals(nativeName), "Native particle batches bypass the compositor");
            if (call.owner.equals("com/nobodiiiii/nexus/ZoneParticleDraw") && call.name.equals(wrapper)) count++;
        }
        check(count == 1, "The scoped particle batch must retain exactly one original draw entry");
    }

    private static void verifyParticleOrigins() {
        var bounds = new ZoneBounds(-1, 0, 0, 1, 0, 16);
        var camera = new ZoneCameraMath.CameraFramePacket(2, new ZoneCameraMath.Vec3(-8, 8, -32), 0, 0, 0,
            90, 0.05f, 300, 32, 32, 0, 1, 1, 1, bounds);
        var layout = new ZoneFrameWire.RenderLayout(1, 1, 32, 32);
        try {
            ZoneRenderCapture.begin(new ZoneFrameWire.RenderFrame(layout, bounds, 1, false, true, camera));
            var fromZone = new ParticleProbe(-0.25, 4, 1);
            var fromMain = new ParticleProbe(0, 4, 1);
            var aboveZone = new ParticleProbe(-4, 16, 1);
            for (var particle : List.of(fromZone, fromMain, aboveZone)) ZoneParticleDraw.born(particle);
            fromZone.moveTo(1, 4, 1);
            fromMain.moveTo(-1, 4, 1);
            for (var particle : List.of(fromZone, fromMain, aboveZone)) ZoneParticleDraw.render(particle, null, null, 0);
            check(fromZone.draws == 0 && fromMain.draws == 1 && aboveZone.draws == 1,
                "Main must render only particles born outside the half-open zone volume");
            ZoneRenderCapture.begin(new ZoneFrameWire.RenderFrame(layout, bounds, 1, true, false, camera));
            for (var particle : List.of(fromZone, fromMain, aboveZone)) ZoneParticleDraw.render(particle, null, null, 0);
            check(fromZone.draws == 1 && fromMain.draws == 1 && aboveZone.draws == 1,
                "Particle origin must survive movement across a negative-coordinate seam");
        } finally { ZoneRenderCapture.detach(); }
        System.out.println("PASS " + Nexus.VERSION + " 粒子出生归属、半开高度和双侧互斥");
    }

    private static final class ParticleProbe extends Particle {
        int draws;
        ParticleProbe(double x, double y, double z) { super(null, x, y, z); }
        void moveTo(double x, double y, double z) { setPos(x, y, z); }
        @Override public ParticleRenderType getRenderType() { return ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT; }
        @Override public void render(VertexConsumer buffer, Camera camera, float partial) { draws++; }
    }

    private static void verify(String script, boolean production) throws Exception {
        MethodNode method = transform(script, production, LEVEL, "filter_zone_column_ticks", "shouldTickBlocksAt", SRG, DESCRIPTOR);
        int returns = 0;
        for (var instruction : method.instructions) {
            if (instruction.getOpcode() != Opcodes.IRETURN) continue;
            var combine = instruction.getPrevious();
            check(combine.getOpcode() == Opcodes.IAND && combine.getPrevious() instanceof MethodInsnNode call
                && call.owner.equals(HOOK) && call.name.equals("canTick"), "Native return can avoid the column scope gate");
            returns++;
        }
        check(returns > 0 && method.visibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("L" + HOOK + "$NativeTickFence;")),
            "Column tick gate did not attest its installation");
    }

    private static void verifyMutation(String script, boolean production) throws Exception {
        MethodNode method = transform(script, production, CHUNK, "track_direct_block_mutations", "setBlockState", BLOCK_SRG, MUTATION);
        verifyEarlyReturn(method, 2, "canMutate", Opcodes.ACONST_NULL, Opcodes.ARETURN, "NativeMutationFence");
        check(ZoneTicketManager.canMutate(null, null), "Ordinary worlds must keep vanilla chunk mutation admission");
    }

    private static void verifyTileFences(String script, boolean production) throws Exception {
        String position = "Lnet/minecraft/core/BlockPos;";
        MethodNode lookup = transform(script, production, CHUNK, "filter_zone_block_entity_lookups", "getBlockEntity", "m_5685_",
            "(" + position + "Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)Lnet/minecraft/world/level/block/entity/BlockEntity;");
        verifyEarlyReturn(lookup, 3, "canReadTile", Opcodes.ACONST_NULL, Opcodes.ARETURN, "NativeTileLookupFence");
        MethodNode ticker = transform(script, production, CHUNK, "filter_zone_block_entity_ticks", "isTicking", "m_156410_", "(" + position + ")Z");
        verifyEarlyReturn(ticker, 2, "canTickTile", Opcodes.ICONST_0, Opcodes.IRETURN, "NativeTileTickFence");
        MethodNode container = transform(script, production, "net/minecraft/world/level/block/entity/HopperBlockEntity",
            "filter_zone_container_lookup", "getContainerAt", "m_59347_", "(Lnet/minecraft/world/level/Level;DDD)Lnet/minecraft/world/Container;");
        verifyEarlyReturn(container, 4, "canReadContainer", Opcodes.ACONST_NULL, Opcodes.ARETURN, "NativeContainerLookupFence");
        check(ZoneTicketManager.canReadTile(null, null, null) && ZoneTicketManager.canTickTile(null, null)
            && ZoneTicketManager.canReadContainer(null, 0, 0, 0), "Ordinary worlds must keep vanilla block-entity admission");
    }

    private static void verifyEarlyReturn(MethodNode method, int arguments, String hook, int deniedValue, int deniedReturn, String marker) {
        var guard = method.instructions.getFirst();
        for (int argument = 0; argument < arguments; argument++) guard = guard.getNext();
        check(guard instanceof MethodInsnNode call && call.owner.equals(HOOK) && call.name.equals(hook), "Native guard must be at method entry");
        var branch = guard.getNext();
        check(branch.getOpcode() == Opcodes.IFNE && branch.getNext().getOpcode() == deniedValue
            && branch.getNext().getNext().getOpcode() == deniedReturn, "Denied operation can reach native code");
        check(method.visibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("L" + HOOK + "$" + marker + ";")),
            "Native fence did not attest its installation");
    }

    private static void verifyEntity(String script, boolean production) throws Exception {
        MethodNode method = transform(script, production, LEVEL, "filter_zone_entity_root_ticks", "tickNonPassenger", ENTITY_SRG, ENTITY_TICK);
        var guard = method.instructions.getFirst().getNext().getNext();
        check(guard instanceof MethodInsnNode call && call.owner.equals(HOOK) && call.name.equals("canTickEntity"), "Entity tick must check its carrier at entry");
        check(guard.getNext().getOpcode() == Opcodes.IFNE && guard.getNext().getNext().getOpcode() == Opcodes.RETURN,
            "Out-of-scope entity can run a native tick");
        check(method.visibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("L" + HOOK + "$NativeEntityFence;")),
            "Entity tick gate did not attest its installation");
        check(ZoneTicketManager.canTickEntity(null, null), "Ordinary worlds must keep vanilla entity tick admission");
    }

    private static void verifyObserver(String script, boolean production) throws Exception {
        MethodNode tick = transform(script, production, PLAYER, "freeze_zone_observer_player_tick", "doTick", "m_9240_", "()V");
        MethodNode save = transform(script, production, PLAYER_LIST, "skip_zone_observer_player_storage", "save", "m_6765_", PLAYER_SAVE);
        checkObserverFence(tick, "NativeObserverTickFence");
        checkObserverFence(save, "NativeObserverSaveFence");
        check(ZoneObserverSession.permitsSimulation(null), "Ordinary players must keep their simulation and saves");
    }

    private static void checkObserverFence(MethodNode method, String marker) {
        var guard = method.instructions.getFirst().getNext();
        check(guard instanceof MethodInsnNode call && call.owner.equals(OBSERVER) && call.name.equals("permitsSimulation")
            && guard.getNext().getOpcode() == Opcodes.IFNE && guard.getNext().getNext().getOpcode() == Opcodes.RETURN,
            "Observer can reach native simulation or player data storage");
        check(method.visibleAnnotations.stream().anyMatch(annotation -> annotation.desc.equals("L" + OBSERVER + "$" + marker + ";")),
            "Observer fence did not attest its installation");
    }

    private static MethodNode transform(String script, boolean production, String owner, String hook, String name,
                                        String srg, String descriptor, String... nestedMappings) throws Exception {
        String srgJar = production && (hook.contains("_particle_") || hook.startsWith("read_zone_mirror_")
            || hook.equals("collect_remote_screen") || hook.equals("prioritize_arrival_chunks")
            || hook.equals("share_zone_world_projection") || hook.equals("capture_zone_world") || hook.equals("center_zone_view_area")
            || hook.equals("filter_zone_terrain_draw"))
            ? System.getProperty("nexus.audit.nativeSrg", System.getProperty("nexus.audit.particleSrg")) : null;
        if (production && (hook.startsWith("nexus_window_") || hook.equals("wake_zone_control") || hook.equals("sync_zone_pause") || hook.endsWith("_zone_packets") || hook.startsWith("route_window_")
            || hook.startsWith("cross_zone_") || hook.startsWith("zone_screen_")
            || hook.equals("scope_zone_entities") || hook.equals("capture_zone_world")
            || hook.equals("schedule_zone_frame") || hook.equals("shutdown_zone_frames") || hook.equals("invalidate_zone_prewarm_light")
            || hook.equals("fence_chat_command_task") || hook.equals("drain_projection_before_stop")
            || hook.equals("avoid_saving_unvalidated_projection_cache") || hook.equals("track_projection_storage")
            || hook.equals("reject_canceled_projection_start")))
            srgJar = System.getProperty("nexus.audit.handoffSrg");
        String nativeName = srgJar == null ? name : srg;
        MethodNode method = nativeMethod(owner, srgJar, nativeName, descriptor);
        if (production && srgJar == null) {
            method.name = srg;
            for (var instruction : method.instructions) {
                if (!(instruction instanceof MethodInsnNode call)) continue;
                for (int i = 0; i < nestedMappings.length; i += 2)
                    if (call.name.equals(nestedMappings[i])) call.name = nestedMappings[i + 1];
            }
        }
        String api = "var ASMAPI = Java.type('net.minecraftforge.coremod.api.ASMAPI');";
        String mappedApi = production ? "var ASMAPI = {mapMethod:function(name){return name;},log:function(){}};"
            : "var ASMAPI = {mapMethod:function(name){return name === '" + srg + "' ? '" + name + "' : name;},log:function(){}};";
        check(script.contains(api), "Missing Forge mapping entry point");
        var engine = new NashornScriptEngineFactory().getScriptEngine(typeName -> typeName.startsWith("org.objectweb.asm."));
        engine.eval(script.replace(api, mappedApi));
        engine.put("method", method);
        check(Boolean.TRUE.equals(engine.eval("var gate = initializeCoreMod()." + hook + ";"
            + "gate.target.methodName === String(method.name) && gate.target.methodDesc === String(method.desc)")), "Wrong native hook target");
        engine.eval("gate.transformer(method)");
        new Analyzer<>(new BasicVerifier()).analyze(owner, method);
        return method;
    }

    private static MethodNode nativeMethod(String owner, String jar, String name, String descriptor) throws IOException {
        ClassNode type = new ClassNode();
        if (jar != null) {
            try (var archive = new ZipFile(jar)) {
                var entry = archive.getEntry(owner + ".class");
                if (entry == null) throw new IOException("Missing SRG class " + owner);
                try (var input = archive.getInputStream(entry)) { new ClassReader(input).accept(type, 0); }
            }
        } else {
            try (var input = ZoneTickGateTest.class.getClassLoader().getResourceAsStream(owner + ".class")) {
                if (input == null) throw new IOException("Missing mapped class " + owner);
                new ClassReader(input).accept(type, 0);
            }
        }
        return type.methods.stream().filter(entry -> entry.name.equals(name) && entry.desc.equals(descriptor))
            .findFirst().orElseThrow(() -> new IOException("Missing native method " + owner + "." + name + descriptor));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
