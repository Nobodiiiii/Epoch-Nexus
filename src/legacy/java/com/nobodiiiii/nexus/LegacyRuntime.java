package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.gpu.*;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/** Shared client and integrated-server entry for Java 8 Forge clients. */
public final class LegacyRuntime implements SessionPlatform {
    static volatile LegacyRuntime current;
    final Minecraft mc;
    private final LegacyControls controls;
    private final ZoneWindowHandoff.Movement<KeyBinding> movement = new ZoneWindowHandoff.Movement<>(
        (binding, scan) -> LegacyControls.scan(binding) == scan && NativeGpuBridge.windowKeyDown(scan),
        LegacyRuntime::setMovement);
    final Path home;
    final boolean lwjgl3;
    private final InstanceLock lock;
    private final BridgeFiles files;
    private final PauseOverride pause = new PauseOverride();
    private final ConcurrentLinkedQueue<Runnable> events = new ConcurrentLinkedQueue<>();
    final LegacyFrames frames;
    final LegacyInput input;
    final LegacyAudio audio;
    volatile LegacyWorld server;
    volatile Boolean displayActive;
    private ZoneWindowHandoff.Restore restore;
    private Thread clientThread;
    private volatile long heartbeat;
    private long reportedHeartbeat;
    private boolean background;
    private Object openingTitle;
    private WeakReference<GuiScreen> packTitle = new WeakReference<>(null);

    static final class BridgeUnavailable extends IllegalStateException {
        BridgeUnavailable(String detail) { super("Win64 bridge unavailable: " + detail); }
    }

    private LegacyRuntime() throws IOException {
        mc = Minecraft.getMinecraft();
        controls = new LegacyControls(mc);
        home = LegacyBindings.home(mc).toRealPath();
        lwjgl3 = hasModernBindings();
        LegacyBindings.validate(lwjgl3);
        GpuBridgeLoader.Result nativeCode = GpuBridgeLoader.load(home, true);
        if (!nativeCode.available()) throw new BridgeUnavailable(nativeCode.detail());
        lock = InstanceLock.acquire(home, version());
        AutoRuntime.initialize(home, version(), lock);
        InventoryTabIcon.prepare(home);
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.initialize(LegacyRuntime.class);
        files = new BridgeFiles(AutoRuntime.controlDirectory(), version());
        files.diagnostics.put("runtime", (lwjgl3 ? "LWJGL 3" : "LWJGL 2") + " / Java " + System.getProperty("java.version"));
        frames = new LegacyFrames(this);
        input = new LegacyInput(this);
        audio = new LegacyAudio(this);
        ZoneLocalSession.install(this);
        ZoneRenderSession.install(new RenderPlatform() {
            @Override public ZoneMapSurface.Column mapColumn(int cx, int cz) {
                return LegacyBindings.mapColumn(mc,cx,cz);
            }
            @Override public void wake() { frames.wake(); }
            @Override public int visible() {
                NativeGpuBridge.WindowInfo here = NativeGpuBridge.windowInfo();
                return here != null && here.visible() ? 1 : 0;
            }
            @Override public void restoreWindow() { NativeGpuBridge.showCurrentWindow(); }
            @Override public ZoneWindowHandoff.Restore bounds() { return restore; }
            @Override public String windowMode() {
                return org.lwjgl.opengl.Display.isFullscreen() ? "display_fullscreen" : "display_windowed";
            }
            @Override public boolean matchesLanding(ZoneLandingFrame frame) {
                return restore != null && frames.matchesLanding(frame);
            }
            @Override public boolean swapLanding() {
                try {
                    org.lwjgl.opengl.Display.swapBuffers();
                    return true;
                } catch (org.lwjgl.LWJGLException failure) {
                    error("zoneFullscreenSwapError", failure);
                    return false;
                }
            }
            @Override public ZoneWindowHandoff.ViewOptions viewOptions() { return LegacyView.viewOptions(mc); }
            @Override public void applyViewOptions(ZoneWindowHandoff.ViewOptions view) { LegacyView.applyViewOptions(mc, view); }
            @Override public boolean follow(ZoneWindowHandoff.Restore next) { return followWindow(next); }
            @Override public ZoneWindowHandoff.Held held() { return heldMovement(); }
            @Override public void arrived(ZoneWindowHandoff.Held held) { arrivedMovement(held); }
            @Override public boolean captureMouse() {
                if (mc.currentScreen != null || !LegacyBindings.inOverworld(mc) || WorldAccess.zoneObserver()) return true;
                if (!controls.focus()) return false;
                movement.check();
                return true;
            }
            @Override public boolean foreground() { return frames.front(); }
            @Override public void onSessionDetach() { execute(() -> frames.detach()); }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            ZoneLocalSession.shutdown();
            try { lock.close(); } catch (IOException ignored) {}
        }, "Epoch Nexus instance lock"));
    }

    static void initialize() {
        if (current != null) return;
        try { current = new LegacyRuntime(); }
        catch (IOException failed) { throw new IllegalStateException("Cannot start Epoch Nexus " + LegacyBindings.VERSION, failed); }
    }

    private static boolean hasModernBindings() {
        try {
            Class.forName("org.lwjgl.opengl.GL32C", false, LegacyRuntime.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException missing) { return false; }
    }

    void start(MinecraftServer local) {
        if (!(local instanceof IntegratedServer) || ((IntegratedServer) local).getPublic() || server != null) return;
        try {
            server = new LegacyWorld(this, local);
            server.open();
        } catch (Exception failed) {
            error("zoneMount", failed);
            if (AutoRuntime.managed()) WorldAccess.fail(failed.toString());
            stop();
            throw new IllegalStateException("Epoch Nexus cannot attach the native save", failed);
        }
    }

    void stop() {
        LegacyWorld active = server;
        if (active != null) {
            active.close();
            server = null;
        }
    }

    void logout(net.minecraft.entity.player.EntityPlayer player) {
        LegacyWorld world = server;
        if (world != null && !world.ended && Thread.currentThread() == world.thread && player == world.resident())
            world.checkpoint();
    }

    void serverTick() {
        LegacyWorld active = server;
        if (active == null || active.ended) return;
        try {
            active.tick();
            checkClientProgress(active.box);
        }
        catch (Exception failed) {
            error("serverLoopError", failed);
            if (WorldAccess.zoneOpening()) WorldAccess.fail(failed.toString());
        }
    }

    // A stalled render loop cannot publish its own status. Sample once from the still
    // ticking integrated server, without posting a fresh heartbeat for the client.
    private void checkClientProgress(LegacyBox box) {
        long last = heartbeat;
        if (last == reportedHeartbeat || box == null || !box.live() || System.nanoTime() - last < 5_000_000_000L) return;
        reportedHeartbeat = last;
        Thread thread = clientThread;
        if (thread == null || !thread.isAlive()) return;
        StringBuilder trace = new StringBuilder("Client tick stalled for 5s, layout ")
            .append(box.manifest().layoutRevision()).append(", ").append(thread.getState());
        StackTraceElement[] stack = thread.getStackTrace();
        for (int i = 0; i < Math.min(48, stack.length); i++) trace.append("\n    at ").append(stack[i]);
        if (heartbeat == last) NexusLog.ERROR.log(trace.toString());
    }

    void clientTick() {
        for (Runnable action; (action = events.poll()) != null;) action.run();
        ZoneLocalSession.tick();
        if (ZoneEntry.waiting() && !AutoRuntime.managed() && hasLevel() && mc.currentScreen==null)
            mc.displayGuiScreen(new EntryScreen());
        ZoneMapSurface.serve();
        audio.update();
        mc.gameSettings.pauseOnLostFocus = pause.update(mc.gameSettings.pauseOnLostFocus,
            ZoneEntry.waiting() || AutoRuntime.managed() || WorldAccess.zonePlayerAttached() || files.needsWorldTick());
        long now = System.nanoTime();
        if (now - heartbeat > 250_000_000L) {
            clientThread = Thread.currentThread();
            heartbeat = now;
            files.diagnostics.put("clientScreen", mc.currentScreen == null ? "" : mc.currentScreen.getClass().getName());
            if (displayActive != null) files.diagnostics.put("zoneDisplayActive", displayActive);
            if (AutoRuntime.managed() && LegacyBindings.clientPlayer(mc) != null)
                files.diagnostics.put("storedItems", LegacyItems.stored(LegacyBindings.clientPlayer(mc).inventory));
            files.heartbeat();
        }
        WorldAccess.client(files, title(), WorldAccess.zoneOpening() && hasServer(), hasLevel() || hasServer(),
            this::open, this::leaveWorld, mc::shutdown, () -> {});
    }

    private void open(String absolute) {
        try {
            ZoneMountSpec mount = WorldAccess.zoneProjection();
            Path save = Paths.get(absolute).toRealPath();
            if (mount == null || !mount.save.equals(save) || !mount.bounds.isBlockBox() ||
                !Files.isRegularFile(save.resolve("level.dat"))) throw new IOException("Invalid native projection");
            // Use the launcher-owned converter with a path derived from the validated mount, never a peer's save name.
            Path saves = Files.createDirectories(home.resolve("saves")).toRealPath();
            if (!saves.getRoot().equals(save.getRoot())) throw new IOException("请把旧版客端和主存档放在同一磁盘");
            String folder = saves.relativize(save).toString();
            controls.open(folder);
        } catch (IOException failed) { throw new IllegalStateException(failed); }
    }

    private final class EntryScreen extends GuiScreen {
        @Override public boolean doesGuiPauseGame() { return false; }
        @Override public void initGui() {
            buttonList.add(new net.minecraft.client.gui.GuiButton(0,width/2-100,height/2+32,
                I18n.format("epoch_nexus.gui.entry_exit")));
        }
        @Override public void updateScreen() {
            if (!ZoneEntry.waiting() && mc.currentScreen==this) mc.displayGuiScreen(null);
        }
        @Override protected void actionPerformed(net.minecraft.client.gui.GuiButton button) { leaveWorld(); }
        @Override protected void keyTyped(char key,int code) { if (code==1) leaveWorld(); }
        @Override public void drawScreen(int x,int y,float partial) {
            drawDefaultBackground();
            net.minecraft.client.gui.FontRenderer font=LegacyActions.font(mc);
            drawCenteredString(font,I18n.format("epoch_nexus.gui.entry_title",ZoneEntry.version()),
                width/2,height/2-36,0xffffff);
            String issue=ZoneEntry.issue();
            String detail=issue.isEmpty() ? I18n.format("epoch_nexus.gui.entry_hint") : I18n.format(issue);
            int line=height/2-12;
            for (Object part:font.listFormattedStringToWidth(detail,Math.max(1,width-32))) {
                if (line>height/2+12) break;
                drawCenteredString(font,(String)part,width/2,line,issue.isEmpty() ? 0xbfbfbf : 0xffbb66);
                line+=11;
            }
            super.drawScreen(x,y,partial);
        }
    }

    @Override public void leaveWorld() {
        LegacyBindings.disconnect(mc);
        controls.leave();
        mc.displayGuiScreen(new GuiMainMenu());
    }

    void error(String key, Throwable failure) {
        String message = failure.toString();
        Object previous = files.diagnostics.put(key, message);
        if (!message.equals(previous)) {
            NexusLog.ERROR.log(key + " " + message,failure);
        }
    }

    @Override public String version() { return LegacyBindings.VERSION; }
    @Override public String loader() { return LegacyBindings.loader(lwjgl3); }
    @Override public String translate(String key) { return I18n.format(key); }
    @Override public void debugMessage(String text) {
        if (LegacyBindings.clientPlayer(mc) != null) LegacyActions.message(mc, text);
    }
    @Override public void debugSummary(String title,String details) {
        if (LegacyBindings.clientPlayer(mc)!=null) LegacyActions.summary(mc,title,details);
    }
    @Override public BridgeFiles bridge() { return files; }
    @Override public boolean hasLevel() { return LegacyBindings.hasLevel(mc); }
    @Override public boolean hasServer() { return mc.getIntegratedServer() != null; }
    @Override public boolean published() {
        IntegratedServer local = mc.getIntegratedServer();
        return local != null && local.getPublic();
    }
    // Only a replacement of the title itself may advertise MENU. Options, world selection and
    // confirmation screens also run without a world and must never accept a takeover.
    void opening(Object event, GuiScreen screen) {
        openingTitle = screen instanceof GuiMainMenu ? event : null;
    }

    void opened(Object event, GuiScreen screen) {
        if (openingTitle == event) packTitle = new WeakReference<>(screen);
        openingTitle = null;
    }

    @Override public boolean title() {
        GuiScreen screen = mc.currentScreen;
        return screen != null && (screen instanceof GuiMainMenu || screen == packTitle.get()) && !hasLevel() && !hasServer();
    }
    @Override public boolean paused() { return !WorldAccess.zoneObserver() && mc.isGamePaused(); }

    @Override public Host eligibleHost() {
        LegacyWorld value = server;
        if (value == null || value.guest || value.ended || published() || !hasLevel() ||
                LegacyBindings.clientPlayer(mc) == null || !LegacyBindings.inOverworld(mc)) return null;
        return new Host(value.server, value.save, LegacyBindings.clientPlayer(mc).getGameProfile().getName(),
            LegacyBindings.clientPlayer(mc).getUniqueID());
    }

    @Override public void execute(Runnable work) { events.offer(work); }
    // Minecraft drains scheduledTasks in runGameLoop before runTick and the native mouse sampler.
    // The session event queue above runs at ClientTickEvent.END and would quantize turns to 20 Hz.
    @Override public void executeInput(Runnable work) { LegacyBindings.executeInput(mc, work); }
    @Override public boolean submit(Consumer<Commands> work) {
        LegacyWorld value = server;
        return value != null && value.submit(work);
    }

    @Override public void tickInput() { input.tick(); }
    @Override public void cross(ZoneHandoffControl.Message message, boolean returned) {
        LegacyWorld value = server;
        if (value != null && !value.input(() -> value.interactions.receive(message, returned)))
            files.diagnostics.put("zoneInteractionError", "交互安全点队列已满");
    }
    @Override public void screen(LoopbackHub.Lease lease, JsonObject data, boolean isInput) {
        input.receive(lease, data, isInput);
    }
    @Override public void detach() { movement.clear(); input.clear(); }
    @Override public void returnToMenu() {
        frames.detach();
        if (!title()) mc.displayGuiScreen(new GuiMainMenu());
    }

    boolean followWindow(ZoneWindowHandoff.Restore next) {
        if ((restore == null) == (next == null)) { restore = next; return false; }
        ZoneWindowHandoff.Restore saved = next != null ? next : restore;
        NativeGpuBridge.WindowStyle before = NativeGpuBridge.windowStyle();
        boolean applied = NativeGpuBridge.borderlessCurrent(next != null, saved.x(), saved.y(), saved.width(), saved.height());
        ZoneWindowHandoff.reportStyle(next != null ? "Enter" : "Exit", before, NativeGpuBridge.windowStyle(), applied);
        if (applied) restore = next;
        return applied;
    }

    // Startup options can request an exclusive monitor before our toggle hook is live.
    // Leave it once on attach, before the peer aligns or either client can take focus.
    void prepareWindow(boolean front) {
        if (!Features.BORDERLESS || !controls.fullscreen()) return;
        controls.exitExclusive();
        if (front) toggleFullscreen();
    }

    boolean toggleFullscreen() {
        if (controls.fullscreen()) return false;
        if (restore != null) {
            // This key requests a return to windowed mode. Even on a failed
            // restore, falling through here would enter exclusive fullscreen.
            followWindow(null);
            return true;
        }
        NativeGpuBridge.WindowInfo here = NativeGpuBridge.windowInfo();
        if (here == null || here.iconic() || here.right() <= here.left() || here.bottom() <= here.top()) return false;
        return followWindow(new ZoneWindowHandoff.Restore(here.left(), here.top(),
            here.right() - here.left(), here.bottom() - here.top(), false));
    }

    ZoneWindowHandoff.Held heldMovement() {
        return heldMovement(false);
    }

    private ZoneWindowHandoff.Held heldMovement(boolean afterScreen) {
        KeyBinding[] bindings = controls.controls();
        int[] codes = new int[bindings.length];
        for (int i=0; i<bindings.length; i++) {
            int key = bindings[i].getKeyCode();
            if (afterScreen && (key == org.lwjgl.input.Keyboard.KEY_ESCAPE || key == mc.gameSettings.keyBindInventory.getKeyCode())) continue;
            codes[i] = LegacyControls.scan(bindings[i]);
        }
        int mask = NativeGpuBridge.movementMask(codes);
        java.util.List<Integer> scans = new java.util.ArrayList<>(codes.length);
        for (int i=0; i<codes.length; i++) scans.add((mask & (1 << i)) == 0 ? 0 : codes[i]);
        return new ZoneWindowHandoff.Held(mask, scans);
    }

    void resumeMovement() {
        // setIngameFocus polls every binding, including the click that closed
        // the remote GUI. Restore only physical movement, with no press count.
        KeyBinding.unPressAllKeys();
        if (mc.inGameHasFocus && org.lwjgl.opengl.Display.isActive())
            movement.begin(heldMovement(true), java.util.Arrays.asList(controls.controls()));
    }

    void arrivedMovement(ZoneWindowHandoff.Held held) {
        // Display.update may have polled local events after the last background tick.
        controls.drainInput();
        background = false;
        movement.begin(mc.currentScreen == null ? held : null, java.util.Arrays.asList(controls.controls()));
    }

    void checkMovement() {
        if (frames.blocksInput()) {
            if (!background) {
                background = true;
                movement.clear();
                controls.releaseInput();
            }
            controls.drainInput();
            return;
        }
        background = false;
        if (!movement.active()) return;
        if (server == null || mc.currentScreen != null || !frames.front() || !ZoneLocalSession.ownsNativePlayer())
            movement.clear();
        else movement.check();
    }

    // Set only the held bit. Toggle bindings interpret setDown(true) as another press.
    private static final class Binding {
        static final java.lang.reflect.Field DOWN = find();
        private static java.lang.reflect.Field find() {
            for (String name : new String[]{"field_74513_e", "pressed", "isDown"}) {
                try {
                    java.lang.reflect.Field field = KeyBinding.class.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {}
            }
            throw new IllegalStateException("无法定位原生按键状态");
        }
    }

    static void setMovement(KeyBinding binding, boolean down) {
        try { Binding.DOWN.set(binding, down); }
        catch (IllegalAccessException failed) { throw new IllegalStateException("无法接续移动按键", failed); }
    }

}
