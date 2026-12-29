package com.nobodiiiii.nexus;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneTelemetry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.debug.GameModeSwitcherScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.*;
import static org.lwjgl.opengl.GL32C.*;

@Mod.EventBusSubscriber(modid = ModIdentity.ID, value = Dist.CLIENT)
public final class RealZoneFixture {
    private static final String SAVE = "NexusFixture";
    private static final String NEW_ITEM = "minecraft:cherry_sapling";
    private static final Path ROOT = root();
    private static final Path CONTROL = ROOT == null ? null : ROOT.resolve("nexus/fixture/" + Nexus.VERSION);
    private static final Map<UUID, EnumMap<ZoneTelemetry.Event, ZoneTelemetry.Sample>> crossings = new LinkedHashMap<>();
    private static final Map<Long, ZoneTelemetry.Sample> displayed = new LinkedHashMap<>();
    private static boolean opened, switcher;
    private static int ticks, modeSwitchVisits;
    private static final ArrayDeque<JsonObject> movement = new ArrayDeque<>();
    private static boolean recordMovement;
    private static String instruction = "";
    private static String working;
    private static volatile String lastChat = "";
    private static UUID witnessMob;

    private static Path root() {
        String raw = System.getenv("NEXUS_REAL_ZONE_TEST_ROOT");
        if (raw == null) return null;
        try {
            Path root = Path.of(raw).toRealPath();
            return Files.isRegularFile(root.resolve(".nexus-real-zone-fixture")) ? root : null;
        } catch (IOException invalid) { return null; }
    }

    @SubscribeEvent
    public static void chat(ServerChatEvent event) {
        if (CONTROL != null) lastChat = FixtureWorld.chatText(event);
    }

    @SubscribeEvent
    public static void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || CONTROL == null) return;
        ticks++;
        var game = Minecraft.getInstance();
        try {
            Path location = game.gameDirectory.toPath().toRealPath();
            if (!location.startsWith(ROOT)) return;
            rememberTimeline();
            boolean nowSwitcher = game.screen instanceof GameModeSwitcherScreen;
            if (nowSwitcher && !switcher) modeSwitchVisits++;
            switcher = nowSwitcher;
            if (game.player != null && !instruction.isEmpty() && ticks % 24 == 0)
                game.player.displayClientMessage(NexusScreen.literal(instruction), true);
            if (recordMovement && game.player != null) rememberMovement(game);
            var requestPath = CONTROL.resolve("request.json");
            if (!Files.isRegularFile(requestPath)) return;
            JsonObject request = JsonParser.parseString(Files.readString(requestPath)).getAsJsonObject();
            String id = request.get("id").getAsString(), action = request.get("action").getAsString();
            Path reply = CONTROL.resolve(id + ".json");
            if (Files.exists(reply) || id.equals(working)) return;
            try { dispatch(game, location, id, action, request, reply); }
            catch (Exception error) { report(reply, null, error); }
        } catch (Exception failure) { failure.printStackTrace(); }
    }

    private static void dispatch(Minecraft game, Path location, String id, String action, JsonObject request, Path reply) throws Exception {
        if (action.equals("open")) {
            if (opened || AutoRuntime.managed() || !(game.screen instanceof TitleScreen)
                || !Files.isRegularFile(location.resolve("saves/" + SAVE + "/.nexus-real-zone-fixture")))
                throw new IOException("Disposable main world is unavailable at the title screen");
            opened = true;
            FixtureWorld.open(game, SAVE);
            report(reply, new JsonObject(), null);
            return;
        }
        if (action.equals("stop")) {
            report(reply, new JsonObject(), null);
            game.stop();
            return;
        }
        if (action.equals("visibility")) {
            long window = game.getWindow().getWindow();
            int visible = org.lwjgl.glfw.GLFW.glfwGetWindowAttrib(window, org.lwjgl.glfw.GLFW.GLFW_VISIBLE);
            boolean title = game.screen instanceof TitleScreen, projection = WorldAccess.zoneProjection() != null;
            if (visible == integer(request, "visible") && title == request.get("title").getAsBoolean()
                && projection == request.get("projection").getAsBoolean()) {
                report(reply, AtomicFiles.objectOf("visible", visible, "titleScreen", title, "projection", projection,
                    "window", org.lwjgl.glfw.GLFWNativeWin32.glfwGetWin32Window(window)), null);
            }
            return;
        }
        if (action.equals("metrics")) {
            var data = diagnostics();
            if (!request.has("mode") || request.get("mode").equals(data.get("zoneRenderMode"))) report(reply, data, null);
            return;
        }
        var server = game.getSingleplayerServer();
        if (game.player == null || server == null || game.level == null) return;
        if (action.equals("renderProbe")) {
            observeFrames(game, id, request, reply);
            return;
        }
        if (action.equals("instruction")) {
            instruction = request.get("text").getAsString();
            if (!instruction.isEmpty()) game.player.displayClientMessage(NexusScreen.literal(instruction), true);
            report(reply, new JsonObject(), null);
            return;
        }
        if (action.equals("armMovement")) {
            movement.clear();
            recordMovement = true;
            report(reply, new JsonObject(), null);
            return;
        }
        if (action.equals("movement")) {
            var result = new JsonArray();
            movement.forEach(result::add);
            report(reply, AtomicFiles.objectOf("ticks", result), null);
            return;
        }
        if (action.equals("geometry")) {
            var window = game.getWindow();
            var target = game.getMainRenderTarget();
            var sync = ZoneRenderSession.frames();
            if (sync == null || sync.config() == null) return;
            var config = sync.config();
            var data = diagnostics();
            data.addProperty("geometryEpoch", config.uiEpoch());
            data.addProperty("width", target.viewWidth);
            data.addProperty("height", target.viewHeight);
            data.addProperty("logicalWidth", window.getScreenWidth());
            data.addProperty("logicalHeight", window.getScreenHeight());
            data.addProperty("guiScale", window.getGuiScale());
            data.addProperty("guiWidth", window.getGuiScaledWidth());
            data.addProperty("guiHeight", window.getGuiScaledHeight());
            var nativeWindow = NativeGpuBridge.windowInfo();
            if (nativeWindow == null) return;
            data.addProperty("hwnd", nativeWindow.hwnd());
            data.addProperty("pid", nativeWindow.pid());
            data.addProperty("foreground", nativeWindow.foreground());
            data.addProperty("focused", game.isWindowActive());
            data.addProperty("visible", nativeWindow.visible());
            data.addProperty("iconic", nativeWindow.iconic());
            data.add("rect", new com.google.gson.Gson().toJsonTree(new int[]{nativeWindow.left(), nativeWindow.top(),
                nativeWindow.right(), nativeWindow.bottom()}));
            data.addProperty("authority", sync.ownsAuthority(config));
            data.addProperty("epoch", config.epoch());
            report(reply, data, null);
            return;
        }
        if (action.equals("screen")) {
            report(reply, screenAction(game, action, request), null);
            return;
        }
        if (action.equals("owner")) {
            var zone = ZoneLocalSession.main();
            if (zone == null) return;
            if (!(zone.storage() instanceof com.nobodiiiii.nexus.runtime.ZoneStorage.Native storage)
                    || storage.manifest() == null) return;
            var state = new com.nobodiiiii.nexus.box.BlockBoxPlayerStore(storage.world(), storage.manifest(),
                game.player.getUUID()).read();
            if (state == null) return;
            long epoch = state.get("playerEpoch").getAsLong();
            String scope = state.get("ownerScope").getAsString();
            report(reply, AtomicFiles.objectOf("epoch", epoch, "scope", scope,
                "phase", state.get("phase").getAsString()), null);
            return;
        }
        if (action.equals("timeline")) {
            long epoch = request.get("epoch").getAsLong();
            var data = new JsonObject();
            var frame = displayed.get(epoch);
            if (frame != null) {
                data.add("displayed", clock(frame));
                data.addProperty("frameLane", frame.lane());
            }
            for (var trace : crossings.values()) {
                var committed = trace.get(COMMITTED);
                if (committed == null || committed.playerEpoch() != epoch) continue;
                var detected = trace.get(CROSS_DETECTED);
                var applied = trace.get(INPUT_APPLIED);
                data.addProperty("crossingId", committed.crossingId().toString());
                data.addProperty("prepared", trace.containsKey(TARGET_PREPARED));
                if (detected != null) data.add("detected", clock(detected));
                data.add("committed", clock(committed));
                if (applied != null) data.add("inputApplied", clock(applied));
                break;
            }
            report(reply, data, null);
            return;
        }
        if (action.startsWith("gui")) {
            panel(game, location, id, action, reply);
            return;
        }
        if (action.equals("slot") || action.equals("text") || action.equals("use") || action.equals("break")
            || action.equals("inventory") || action.equals("closeLocalScreen")) {
            report(reply, clientAction(game, action, request), null);
            return;
        }
        working = id;
        var playerId = game.player.getUUID();
        server.execute(() -> {
            try { report(reply, playerAction(server.getPlayerList().getPlayer(playerId), action, request), null); }
            catch (Exception failure) { report(reply, null, failure); }
            finally { game.execute(() -> working = null); }
        });
    }

    private static JsonObject screenAction(Minecraft game, String action, JsonObject request) {
        var window = game.getWindow();
        var current = game.screen;
        var view = game.gameRenderer.getMainCamera();
        var stats = Nexus.bridge().diagnostics;
        var sync = ZoneRenderSession.frames();
        var config = sync == null ? null : sync.config();
        var result = AtomicFiles.objectOf("screen", current == null ? "" : current.getClass().getSimpleName(),
            "route", stats.getOrDefault("zoneInputRoute", "LOCAL_PLAY"),
            "reading", ZoneRemoteUi.reading(), "writing", ZoneRemoteUi.writing(), "mouseGrabbed", game.mouseHandler.isMouseGrabbed(),
            "phase", ZoneInputRouter.phase().name(), "modeSwitchVisits", modeSwitchVisits,
            "yaw", game.player.getYRot(), "pitch", game.player.getXRot(), "cameraYaw", view.getYRot(), "cameraPitch", view.getXRot(),
            "useDown", game.options.keyUse.isDown(), "uiPresented", stats.get("zoneUiPresented"),
            "uiRevision", stats.get("zoneUiRevision"), "uiBackend", stats.get("zoneUiBackend"),
            "uiGeometryEpoch", stats.get("zoneUiPresentedGeometryEpoch"), "geometryEpoch", config == null ? 0 : config.uiEpoch());
        if (current instanceof AbstractContainerScreen<?> container && request.has("slot")) {
            var slot = container.getMenu().slots.get(integer(request, "slot"));
            result.addProperty("x", (container.getGuiLeft() + slot.x + 8.0) / window.getGuiScaledWidth());
            result.addProperty("y", (container.getGuiTop() + slot.y + 8.0) / window.getGuiScaledHeight());
            result.addProperty("carried", container.getMenu().getCarried().getCount());
            result.addProperty("slotCount", slot.getItem().getCount());
        }
        return result;
    }

    private static void rememberMovement(Minecraft game) {
        var sync = ZoneRenderSession.frames();
        if (sync == null || sync.localWindow() == null) return;
        var window = NativeGpuBridge.windowInfo();
        if (window == null) return;
        var clock = NativeGpuBridge.clock();
        var player = game.player;
        if (movement.size() >= 180) movement.removeFirst();
        movement.addLast(AtomicFiles.objectOf("qpc", clock.qpc(), "foreground", window.foreground(), "visible", window.visible(),
            "iconic", window.iconic(), "active", ZoneLocalSession.ownsAuthority() && !WorldAccess.zoneObserver(),
            "epoch", ZoneNativeInput.playerEpoch(), "forward", game.options.keyUp.isDown(), "sprinting", player.isSprinting(),
            "x", player.getX(), "y", player.getY(), "z", player.getZ(), "tick", ticks));
    }

    private static JsonObject clock(ZoneTelemetry.Sample event) {
        // System.nanoTime is JVM-local. Align each sample to the shared Windows QPC clock in its own JVM.
        long best = Long.MAX_VALUE, stamp = 0, frequency = 0;
        for (int i = 0; i < 4; i++) {
            long a = System.nanoTime();
            var local = NativeGpuBridge.clock();
            long b = System.nanoTime();
            if (b - a < best) {
                best = b - a;
                frequency = local.frequency();
                stamp = local.qpc() + Math.round((event.clock().qpc() - (a + (b - a) / 2)) * (frequency / 1e9));
            }
        }
        return AtomicFiles.objectOf("qpc", stamp, "frequency", frequency, "calibrationNanos", best);
    }

    private static double percentile(java.util.List<Long> values, double percentile) {
        return values.get((int) Math.ceil(values.size() * percentile) - 1) / 1_000_000.0;
    }

    private static void copyWitnessRegion(RenderTarget target, RenderTarget witness, int left, int bottom, int right, int top) {
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING), draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        try {
            glDisable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, witness.frameBufferId);
            glBlitFramebuffer(left, bottom, right, top, 0, 0, witness.viewWidth, witness.viewHeight,
                GL_COLOR_BUFFER_BIT, GL_NEAREST);
        } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            if (scissor) glEnable(GL_SCISSOR_TEST);
        }
    }

    private static void observeFrames(Minecraft game, String id, JsonObject request, Path reply) {
        working = id;
        String kind = request.get("kind").getAsString();
        String mode = request.has("mode") ? request.get("mode").getAsString() : "";
        boolean foreground = request.has("foreground") && request.get("foreground").getAsBoolean();
        boolean samplesPixels = !kind.equals("timing");
        int count = integer(request, "count");
        if (count < 2 || count > 180) {
            working = null;
            throw new IllegalArgumentException("Invalid frame probe budget");
        }
        var frames = new JsonArray();
        var intervals = new ArrayList<Long>();
        var witness = samplesPixels ? new TextureTarget(256, 192, false, Minecraft.ON_OSX) : null;
        int[] downsampled = witness == null ? null : new int[witness.width * witness.height];
        int[] surface = kind.endsWith("Ground") ? new int[64] : null;
        int[] entityPixels = kind.equals("entity") ? new int[384 * 320] : null;
        var readback = witness == null ? null : org.lwjgl.BufferUtils.createIntBuffer(
            entityPixels == null ? downsampled.length : entityPixels.length);
        int[] colors = new int[6], size = new int[2], missing = new int[2];
        long[] previous = {0};
        double[] origin = {game.player.getYRot(), game.player.getZ()};
        double[] yawBounds = {origin[0], origin[0]};
        float startPitch = game.player.getXRot();
        boolean motion = request.has("motion") && request.get("motion").getAsBoolean();
        long start = System.nanoTime();

        if (witness != null) ZoneFramePresenter.presentDiagnostics = target -> {
            if (request.has("snapshot") && request.get("snapshot").getAsBoolean() && frames.size() == count / 2) {
                try (var image = net.minecraft.client.Screenshot.takeScreenshot(target)) {
                    image.writeToFile(CONTROL.resolve(UUID.fromString(id) + ".png"));
                } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
            }
            size[0] = target.viewWidth;
            size[1] = target.viewHeight;
            java.util.Arrays.fill(colors, 0);
            copyWitnessRegion(target, witness, 0, 0, target.viewWidth, target.viewHeight);
            capturePatch(witness, witness.width, witness.height, .5, .5, readback, downsampled);
            var scene = new BitGrid(witness.width, witness.height);
            for (int y = 0; y < witness.height; y++) for (int x = 0; x < witness.width; x++) {
                int pixel = downsampled[y * witness.width + x];
                int r = pixel & 255, g = pixel >>> 8 & 255, b = pixel >>> 16 & 255;
                if (x >= 40 && x < 216 && y >= 30 && y < 165) {
                    boolean magenta = r > 65 && b > 48 && r > g + 28 && b > g + 22;
                    if (magenta) { colors[0]++; scene.set(x, y); }
                    if (g > 65 && g > r + 35 && g > b + 22) colors[1]++;
                }
                if ((pixel & 0xffffff) != 0) colors[3]++;
            }
            if (surface != null) {
                // Keep the witness on the owned platform, clear of the GUI-scaled crosshair.
                capturePatch(target, 8, 8, .535, .55, readback, surface);
                for (int pixel : surface) {
                    int r = pixel & 255, g = pixel >>> 8 & 255, b = pixel >>> 16 & 255;
                    if (kind.equals("specialGround") ? b > 55 && b > g + 28 && b > r + 28 : r > 70 && r > g + 40 && r > b + 40)
                        colors[2]++;
                    if (g > 65 && g > r + 35 && g > b + 22) colors[5]++;
                }
            }
            colors[4] = scene.whiteHoles(downsampled);
            if (entityPixels != null) {
                capturePatch(target, 384, 320, .5, .47, readback, entityPixels);
                var nativeEntity = new BitGrid(384, 320);
                for (int i = 0; i < entityPixels.length; i++) {
                    int pixel = entityPixels[i];
                    int r = pixel & 255, g = pixel >>> 8 & 255, b = pixel >>> 16 & 255;
                    if (r > 65 && b > 48 && r > g + 28 && b > g + 22) nativeEntity.entity.set(i);
                }
                colors[4] += nativeEntity.whiteHoles(entityPixels);
            }
        };
        ZoneFramePresenter.swapDiagnostics = swapped -> {
            var window = NativeGpuBridge.windowInfo();
            var stats = Nexus.bridge().diagnostics;
            var renderMode = stats.get("zoneRenderMode");
            long now = System.nanoTime();
            boolean active = window != null && (!foreground || window.foreground()) && ZoneLocalSession.ownsAuthority();
            boolean accepted = swapped && active && (mode.isEmpty() || mode.equals(renderMode));
            if (previous[0] != 0 && !accepted) {
                if (!swapped || !active) missing[0]++;
                else missing[1]++;
            }
            if (accepted) {
                if (previous[0] != 0) intervals.add(now - previous[0]);
                previous[0] = now;
                var target = game.getMainRenderTarget();
                size[0] = target.viewWidth;
                size[1] = target.viewHeight;
                if (samplesPixels) {
                    frames.add(AtomicFiles.objectOf("entityPixels", colors[0], "undergroundPixels", colors[1],
                        "surfacePixels", colors[2], "litPixels", colors[3], "whiteHoles", colors[4], "foreignSurfacePixels", colors[5],
                        "backend", stats.get("zonePresentedBackend"), "sample", stats.get("zoneComposedCameraSample"),
                        "donor", stats.get("zoneCompositeDonorSample"), "epoch", stats.get("zonePresentedEpoch")));
                }
                if (motion && intervals.size() < count) {
                    // A bounded scene trajectory drives world pose, independently of the physical input checks.
                    if (HandoffFence.grounded(game.player)) {
                        var velocity = game.player.getDeltaMovement();
                        game.player.setDeltaMovement(velocity.x, velocity.y, .033);
                    }
                    float yaw = (float) (origin[0] + 1.1 * Math.sin(intervals.size() * .045));
                    game.player.setYRot(yaw);
                    yawBounds[0] = Math.min(yawBounds[0], yaw);
                    yawBounds[1] = Math.max(yawBounds[1], yaw);
                    game.player.setXRot(startPitch);
                }
            }
            if (intervals.size() < count && now - start < 18_000_000_000L) return;
            ZoneFramePresenter.presentDiagnostics = null;
            ZoneFramePresenter.swapDiagnostics = null;
            if (witness != null) witness.destroyBuffers();
            working = null;
            intervals.sort(Long::compare);
            report(reply, AtomicFiles.objectOf("mode", mode, "width", size[0], "height", size[1], "count", intervals.size(),
                "intervalsNs", new com.google.gson.Gson().toJsonTree(intervals),
                "p50FrameMs", intervals.isEmpty() ? 0 : percentile(intervals, .5),
                "p95FrameMs", intervals.isEmpty() ? 0 : percentile(intervals, .95),
                "skippedSwaps", missing[0], "modeChanges", missing[1], "frames", frames,
                "yawRange", yawBounds[1] - yawBounds[0], "deltaZ", game.player.getZ() - origin[1]), null);
        };
    }

    private record BitGrid(int width, int height, java.util.BitSet entity) {
        BitGrid(int width, int height) { this(width, height, new java.util.BitSet(width * height)); }
        void set(int x, int y) { entity.set(y * width + x); }
        int whiteHoles(int[] rgba) {
            int count = 0;
            for (int i = width + 1; i < rgba.length - width - 1; i++) {
                if (!entity.get(i) && (entity.get(i - 1) && entity.get(i + 1) || entity.get(i - width) && entity.get(i + width))) {
                    int value = rgba[i];
                    if ((value & 255) > 224 && (value >>> 8 & 255) > 224 && (value >>> 16 & 255) > 224) count++;
                }
            }
            return count;
        }
    }

    private static void capturePatch(RenderTarget target, int width, int height, double x, double y,
                                     java.nio.IntBuffer pixels, int[] result) {
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING), pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int row = glGetInteger(GL_PACK_ROW_LENGTH), skipX = glGetInteger(GL_PACK_SKIP_PIXELS), skipY = glGetInteger(GL_PACK_SKIP_ROWS);
        try {
            pixels.clear().limit(result.length);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0);
            int left = Math.max(0, Math.min(target.viewWidth - width, (int) (target.viewWidth * x) - width / 2));
            int bottom = Math.max(0, Math.min(target.viewHeight - height, (int) (target.viewHeight * y) - height / 2));
            glReadPixels(left, bottom, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            pixels.get(result);
        } finally {
            glPixelStorei(GL_PACK_ROW_LENGTH, row);
            glPixelStorei(GL_PACK_SKIP_PIXELS, skipX);
            glPixelStorei(GL_PACK_SKIP_ROWS, skipY);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        }
    }

    private static void rememberTimeline() {
        var sync = ZoneRenderSession.frames();
        var timeline = sync == null ? null : sync.timeline();
        if (timeline == null) return;
        for (var event : timeline.snapshot()) {
            if (event.event() == DISPLAYED) displayed.putIfAbsent(event.playerEpoch(), event);
            if (event.crossingId() != null) crossings.computeIfAbsent(event.crossingId(),
                ignored -> new EnumMap<>(ZoneTelemetry.Event.class)).putIfAbsent(event.event(), event);
        }
    }

    private static JsonObject diagnostics() {
        var result = new JsonObject();
        for (var entry : Nexus.bridge().diagnostics.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Number number) result.addProperty(entry.getKey(), number);
            else if (value instanceof String string) result.addProperty(entry.getKey(), string);
            else if (value instanceof Boolean flag) result.addProperty(entry.getKey(), flag);
        }
        return result;
    }

    private static void panel(Minecraft game, Path location, String id, String action, Path reply) throws Exception {
        if (!(game.screen instanceof NexusScreen)) {
            NexusScreen.open(NexusScreen.Tab.GRID);
            return;
        }
        if (game.isPaused()) throw new IOException("NexusScreen paused the native server");
        var panelField = NexusScreen.class.getDeclaredField("panel");
        panelField.setAccessible(true);
        var stateField = NexusPanel.class.getDeclaredField("state");
        stateField.setAccessible(true);
        var state = (ZonePanelState) stateField.get(panelField.get(game.screen));
        var desired = state.view().targets().stream().filter(t -> t.ready() && t.version().equals("1.18.2")).findFirst();
        if (!state.view().hostReady() || desired.isEmpty() && !action.equals("guiUnlock")) return;
        if (action.equals("guiOnline")) {
            report(reply, AtomicFiles.objectOf("instance", desired.get().id(), "status", desired.get().source()), null);
            return;
        }
        ZonePanelState.Action change;
        if (action.equals("guiUnlock")) {
            state.requestUnlockAll();
            change = state.confirm();
        } else {
            state.select(desired.get());
            change = state.toggle(new ChunkKey(-1, action.equals("guiCreate") ? 0 : 1));
            if (action.equals("guiCreate")) {
                if (change != null) throw new IOException("The first grid action requires confirmation");
                change = state.confirm();
            }
        }
        if (change == null) throw new IOException("Grid action unavailable");
        working = id;
        var endpoint = ZoneUiRuntime.Endpoint.capture(location, game.player.getUUID());
        ZoneUiRuntime.submit(endpoint, change).whenComplete((message, error) -> game.execute(() -> {
            report(reply, AtomicFiles.objectOf("message", message), error);
            if (game.screen instanceof NexusScreen) game.setScreen(null);
            working = null;
        }));
    }

    private static JsonObject clientAction(Minecraft game, String action, JsonObject request) throws Exception {
        var player = game.player;
        if (!ZoneLocalSession.ownsAuthority() || WorldAccess.zoneObserver())
            throw new IOException("Client action requires the current native player: " + action);
        switch (action) {
            case "slot" -> player.getInventory().selected = integer(request, "slot");
            case "text" -> FixtureWorld.text(game, request.get("text").getAsString());
            case "inventory" -> game.setScreen(new InventoryScreen(player));
            case "closeLocalScreen" -> {
                if (ZoneRemoteUi.reading() != 0 || ZoneRemoteUi.writing() != 0)
                    throw new IOException("Only the local Screen uses this operation");
                if (game.screen != null) game.screen.onClose();
            }
            case "use" -> {
                var pos = position(request);
                var hit = new BlockHitResult(Vec3.atCenterOf(pos).add(0, .5, 0), Direction.UP, pos, false);
                var result = FixtureWorld.use(game, hit);
                return AtomicFiles.objectOf("result", result.toString(), "consumed", result.consumesAction());
            }
            case "break" -> {
                return AtomicFiles.objectOf("accepted", game.gameMode.startDestroyBlock(position(request), Direction.UP));
            }
            default -> throw new IOException("Unknown client operation " + action);
        }
        return AtomicFiles.objectOf("clientMode", game.gameMode.getPlayerMode().getName());
    }

    private static JsonObject playerAction(ServerPlayer player, String action, JsonObject request) throws IOException {
        if (player == null) throw new IOException("No native player");
        var level = (net.minecraft.server.level.ServerLevel)player.getCommandSenderWorld();
        switch (action) {
            case "setup" -> {
                for (int x = -12; x <= 12; x++) for (int z = 6; z <= 14; z++) platform(level, x, z);
                for (int x = 42; x <= 52; x++) for (int z = 6; z <= 13; z++) platform(level, x, z);
                for (int z = 1; z <= 6; z++) {
                    for (int x = 0; x <= 7; x++) {
                        platform(level, x, z);
                        level.setBlockAndUpdate(new BlockPos(x, 63, z), Blocks.RED_CONCRETE.defaultBlockState());
                    }
                    for (int x = -11; x < 0; x++) for (int y = 57; y <= 67; y++)
                        level.setBlockAndUpdate(new BlockPos(x, y, z),
                            (y == 57 || x == -11 ? Blocks.EMERALD_BLOCK : Blocks.AIR).defaultBlockState());
                }
                for (int z = 17; z <= 23; z++) {
                    for (int x = -8; x < 0; x++) {
                        platform(level, x, z);
                        level.setBlockAndUpdate(new BlockPos(x, 63, z), Blocks.BLUE_CONCRETE.defaultBlockState());
                    }
                    for (int x = 0; x <= 10; x++) for (int y = 57; y <= 67; y++)
                        level.setBlockAndUpdate(new BlockPos(x, y, z),
                            (y == 57 || x == 10 ? Blocks.EMERALD_BLOCK : Blocks.AIR).defaultBlockState());
                }
                for (int x : new int[]{-3, 3, 47}) {
                    level.setBlockAndUpdate(new BlockPos(x, 64, 8), Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR));
                }
                for (int x : new int[]{-1, 0}) level.setBlockAndUpdate(new BlockPos(x, 64, 7),
                    Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR));
                for (int x : new int[]{-1, 0}) level.setBlockAndUpdate(new BlockPos(x, 64, 9), Blocks.DIRT.defaultBlockState());
                chest(level, new BlockPos(0, 64, 11), new ItemStack(Items.GOLD_NUGGET, 5), ItemStack.EMPTY);
                chest(level, new BlockPos(5, 64, 11), new ItemStack(Items.BREAD, 2), ItemStack.EMPTY);
                chest(level, new BlockPos(-1, 64, 11), new ItemStack(Items.EMERALD, 6), new ItemStack(Items.GOLD_NUGGET, 4));
                chest(level, new BlockPos(-5, 64, 11), new ItemStack(Items.BREAD, 3), ItemStack.EMPTY);
                for (int x = -9; x <= 6; x++) for (int z = 4; z <= 15; z++) {
                    level.setBlockAndUpdate(new BlockPos(x, -49, z), Blocks.SEA_LANTERN.defaultBlockState());
                    for (int y = -48; y <= -44; y++) level.setBlockAndUpdate(new BlockPos(x, y, z),
                        (x == -9 || x == 6 || z == 4 || z == 15 || y == -44 ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                }
                for (int z = 6; z <= 14; z++) for (int y = -48; y <= -45; y++)
                    level.setBlockAndUpdate(new BlockPos(-6, y, z), Blocks.EMERALD_BLOCK.defaultBlockState());
                player.getInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 32));
                player.getInventory().setItem(1, new ItemStack(Items.IRON_PICKAXE));
                player.getInventory().setItem(2, new ItemStack(Items.CHEST, 16));
                player.getInventory().setItem(8, new ItemStack(Items.DIAMOND, 17));
                var newer = ForgeRegistries.ITEMS.getValue(new ResourceLocation(NEW_ITEM));
                if (newer == null || newer == Items.AIR) throw new IOException("Fixture item unavailable in main");
                player.getInventory().setItem(7, new ItemStack(newer, 3));
                player.connection.teleport(2.5, 64, 9.5, 90, 15);
            }
            case "glassWitness" -> {
                for (int z = 12; z <= 14; z++) for (int y = 64; y <= 66; y++) {
                    level.setBlockAndUpdate(new BlockPos(-3, y, z), Blocks.SEA_LANTERN.defaultBlockState());
                    level.setBlockAndUpdate(new BlockPos(-1, y, z),
                        (request.get("tinted").getAsBoolean() && z == 13 ? Blocks.CYAN_STAINED_GLASS : Blocks.AIR).defaultBlockState());
                }
            }
            case "mob" -> {
                var existing = witnessMob == null ? null : level.getEntity(witnessMob);
                if (existing != null) existing.discard();
                witnessMob = null;
                if (request.get("present").getAsBoolean()) {
                    var sheep = EntityType.SHEEP.create(level);
                    if (sheep == null) throw new IOException("Fixture mob type unavailable");
                    sheep.moveTo(request.get("x").getAsDouble(), request.get("y").getAsDouble(), request.get("z").getAsDouble(), -90, 0);
                    sheep.setNoAi(true);
                    sheep.setColor(DyeColor.MAGENTA);
                    if (!level.addFreshEntity(sheep)) throw new IOException("Fixture mob rejected by its owner");
                    witnessMob = sheep.getUUID();
                }
            }
            case "position" -> {
                if (WorldAccess.zoneObserver()) throw new IOException("Cannot move the observer shell");
                player.connection.teleport(request.get("x").getAsDouble(), request.get("y").getAsDouble(),
                    request.get("z").getAsDouble(), request.get("yaw").getAsFloat(), request.get("pitch").getAsFloat());
            }
            case "sample", "block", "chests" -> { }
            default -> throw new IOException("Unknown server operation " + action);
        }
        var item = player.getInventory().getItem(7);
        var data = AtomicFiles.objectOf("mode", player.gameMode.getGameModeForPlayer().getName(),
            "writable", !WorldAccess.zoneObserver(), "epoch", ZoneNativeInput.playerEpoch(), "cheats", player.hasPermissions(2),
            "selected", player.getInventory().selected, "diamonds", player.getInventory().countItem(Items.DIAMOND),
            "sticks", player.getInventory().countItem(Items.STICK), "flying", player.getAbilities().flying,
            "item", String.valueOf(ForgeRegistries.ITEMS.getKey(item.getItem())), "itemCount", item.getCount(),
            "storedId", item.getTag() == null ? "" : item.getTag().getString("NexusOriginalId"),
            "lastChat", lastChat, "x", player.getX(), "y", player.getY(), "z", player.getZ(),
            "yaw", player.getYRot(), "pitch", player.getXRot(), "tick", level.getServer().getTickCount());
        data.addProperty("inventoryLocked", ZoneCrossInteraction.lends(player));
        data.addProperty("emeralds", player.getInventory().countItem(Items.EMERALD));
        data.addProperty("goldNuggets", player.getInventory().countItem(Items.GOLD_NUGGET));
        data.addProperty("bread", player.getInventory().countItem(Items.BREAD));
        data.addProperty("menu", player.containerMenu.containerId);
        data.addProperty("sprinting", player.isSprinting());
        data.addProperty("heldItem", String.valueOf(ForgeRegistries.ITEMS.getKey(player.getMainHandItem().getItem())));
        if (action.equals("chests")) {
            var chests = new com.google.gson.JsonArray();
            for (var pos : BlockPos.betweenClosed(-12, 63, 3, 12, 70, 15))
                if (level.getBlockState(pos).is(Blocks.CHEST)) chests.add(pos.toShortString());
            data.add("chests", chests);
        }
        if (action.equals("block")) {
            var state = level.getBlockState(position(request));
            data.addProperty("block", String.valueOf(ForgeRegistries.BLOCKS.getKey(state.getBlock())));
            if (state.hasProperty(LeverBlock.POWERED)) data.addProperty("powered", state.getValue(LeverBlock.POWERED));
            if (level.getBlockEntity(position(request)) instanceof ChestBlockEntity chest) {
                data.addProperty("slot0", chest.getItem(0).getCount());
                data.addProperty("slot1", chest.getItem(1).getCount());
            }
        }
        return data;
    }

    private static void chest(net.minecraft.server.level.ServerLevel level, BlockPos pos, ItemStack first, ItemStack second) {
        level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState());
        if (level.getBlockEntity(pos) instanceof ChestBlockEntity chest) {
            chest.setItem(0, first);
            chest.setItem(1, second);
        }
    }

    private static void platform(net.minecraft.server.level.ServerLevel level, int x, int z) {
        level.setBlockAndUpdate(new BlockPos(x, 63, z), Blocks.STONE.defaultBlockState());
        for (int y = 64; y <= 68; y++) level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
    }

    private static BlockPos position(JsonObject request) {
        return new BlockPos(integer(request, "x"), integer(request, "y"), integer(request, "z"));
    }

    private static int integer(JsonObject request, String field) { return request.get(field).getAsInt(); }

    private static void report(Path path, JsonObject data, Throwable failure) {
        var result = data == null ? new JsonObject() : data;
        if (failure != null) {
            result.addProperty("error", failure.toString());
            failure.printStackTrace();
        }
        try {
            Path temporary = Files.createTempFile(path.getParent(), "reply-", ".tmp");
            Files.writeString(temporary, result.toString());
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) { error.printStackTrace(); }
    }
}
