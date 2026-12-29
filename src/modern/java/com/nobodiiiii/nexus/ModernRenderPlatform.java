package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.glfw.GLFW.*;

/** Modern client windowing, viewport sampling and presentation hooks. */
final class ModernRenderPlatform implements RenderPlatform {
    static final ModernRenderPlatform INSTANCE = new ModernRenderPlatform();
    private Minecraft client() { return Minecraft.getInstance(); }

    @Override public ZoneMapSurface.Column mapColumn(int cx, int cz) {
        var level = client().level;
        if (level == null || level.dimension() != Level.OVERWORLD) return null;
        var chunk = level.getChunkSource().getChunkNow(cx,cz);
        if (chunk == null || !chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE)) return null;
        return new ZoneMapSurface.Column(level.getMinBuildHeight()) {
            private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            @Override int top(int x, int z) { return chunk.getHeight(Heightmap.Types.WORLD_SURFACE,x,z); }
            @Override int color(int x, int y, int z) {
                var section = chunk.getSection(chunk.getSectionIndex(y));
                if (section.hasOnlyAir()) return CLEAR;
                var state = section.getBlockState(x & 15,y & 15,z & 15);
                if (state.getBlock() instanceof ZoneProxyBlock) return UNKNOWN;
                var color = state.getMapColor(level,pos.set(x,y,z));
                return color == ForgeWorldAdapter.NO_COLOR ? CLEAR : color.col;
            }
        };
    }

    @Override public void wake() { ZoneFramePresenter.wake(); }
    @Override public int visible() { return glfwGetWindowAttrib(client().getWindow().getWindow(), GLFW_VISIBLE); }

    @Override public void restoreWindow() {
        long handle = client().getWindow().getWindow();
        int focus = glfwGetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW);
        try {
            glfwSetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW, GLFW_FALSE);
            glfwShowWindow(handle);
        } finally {
            glfwSetWindowAttrib(handle, GLFW_FOCUS_ON_SHOW, focus);
        }
    }

    @Override public boolean follow(ZoneWindowHandoff.Restore bounds) { return BorderlessWindow.follow(client(), bounds); }
    @Override public ZoneWindowHandoff.Restore bounds() { return BorderlessWindow.restoreBounds(); }
    @Override public boolean fullscreen() { return client().getWindow().isFullscreen(); }
    @Override public String windowMode() {
        long handle = client().getWindow().getWindow();
        if (glfwGetWindowMonitor(handle) != 0) return "glfw_monitor";
        return glfwGetWindowAttrib(handle, GLFW_DECORATED) == GLFW_FALSE ? "glfw_borderless" : "glfw_decorated";
    }
    @Override public boolean matchesLanding(ZoneLandingFrame frame) {
        var window = client().getWindow();
        var target = client().getMainRenderTarget();
        return window.isFullscreen() && frame.matches(target.frameBufferId, target.getColorTextureId(),
            target.viewWidth, target.viewHeight, window.getWidth(), window.getHeight());
    }
    @Override public boolean swapLanding() {
        glfwSwapBuffers(client().getWindow().getWindow());
        return true;
    }
    @Override public ZoneWindowHandoff.ViewOptions viewOptions() { return ClientSettingsSync.viewOptions(client()); }
    @Override public void applyViewOptions(ZoneWindowHandoff.ViewOptions view) { ClientSettingsSync.applyViewOptions(client(), view); }
    @Override public ZoneWindowHandoff.Held held() { return ZoneInputRouter.heldMovement(); }
    @Override public void arrived(ZoneWindowHandoff.Held held) { ZoneInputRouter.arrived(client(), held); }
    @Override public boolean captureMouse() {
        var mc = client();
        if (mc.screen != null || mc.getOverlay() != null || mc.player == null || !ZoneInputRouter.movementAllowed()) return true;
        if (!mc.isWindowActive()) return false;
        if (!mc.mouseHandler.isMouseGrabbed()) mc.mouseHandler.grabMouse();
        return mc.mouseHandler.isMouseGrabbed();
    }

    @Override public void onSessionDetach() {
        var mc = client();
        mc.execute(() -> {
            ZoneFramePresenter.restoreWindow(mc);
            ZoneCameraClient.detach();
        });
    }

    /** Sample GLFW, Window and Main RT together, before binding this render's framebuffer. */
    static UiGeometry sampleGeometry(Minecraft client) {
        var window = client.getWindow();
        var target = client.getMainRenderTarget();
        try (var stack = MemoryStack.stackPush()) {
            var w = stack.mallocInt(1);
            var h = stack.mallocInt(1);
            glfwGetFramebufferSize(window.getWindow(), w, h);
            int physicalWidth = w.get(0), physicalHeight = h.get(0);
            if (physicalWidth < 1 || physicalHeight < 1) return null;
            glfwGetWindowSize(window.getWindow(), w, h);
            var x = stack.mallocFloat(1);
            var y = stack.mallocFloat(1);
            glfwGetWindowContentScale(window.getWindow(), x, y);
            return new UiGeometry(physicalWidth, physicalHeight, window.getWidth(), window.getHeight(),
                target.viewWidth, target.viewHeight, target.width, target.height, w.get(0), h.get(0), x.get(0), y.get(0),
                window.getGuiScale(), window.getGuiScaledWidth(), window.getGuiScaledHeight());
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
    }
}
