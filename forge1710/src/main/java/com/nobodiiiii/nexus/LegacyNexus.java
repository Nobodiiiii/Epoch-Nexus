package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.*;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.event.world.ChunkWatchEvent;
import java.lang.ref.WeakReference;
import java.util.List;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import cpw.mods.fml.common.FMLCommonHandler;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkDataEvent;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;

@Mod(modid = ModIdentity.ID, name = "Epoch Nexus", version = LegacyBuild.RELEASE,
    acceptedMinecraftVersions = "[1.7.10]", acceptableRemoteVersions = "*",
    dependencies = "required-after:Forge@[10.13.4.1614,);required-after:unimixins@[0.1.23,);"
        + "required-after:gtnhlib@[0.11.19,);required-after:angelica;required-after:lwjgl3ify")
public final class LegacyNexus {
    static LegacyNexus mod;
    private boolean observerVignette;

    @Mod.EventHandler public void preInit(FMLPreInitializationEvent event) {
        if (!event.getSide().isClient()) return;
        mod = this;
        LegacyContent.register();
        if (!Features.SESSION) return;
        try { LegacyRuntime.initialize(); }
        catch (LegacyRuntime.BridgeUnavailable unavailable) {
            com.nobodiiiii.nexus.bridge.NexusLog.ERROR.log(unavailable.getMessage()
                + ". Cross-instance sessions disabled. Only worlds without active mounts can open.");
            return;
        }
        LegacyTickets.register(this,location->{
            net.minecraft.world.ChunkCoordIntPair pos=(net.minecraft.world.ChunkCoordIntPair)location;
            int x=pos.chunkXPos,z=pos.chunkZPos;
            return x < -ChunkKey.LIMIT || x >= ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z >= ChunkKey.LIMIT
                ? null : new ChunkKey(x,z);
        });
        if (Features.LEGACY_INVENTORY || Features.HANDOFF_MANUAL) MinecraftForge.EVENT_BUS.register(new InventoryEvents());
        MinecraftForge.EVENT_BUS.register(this);
        FMLCommonHandler.instance().bus().register(this);
    }

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (!event.getSide().isClient()) return;
        LegacyContent.init();
        if (LegacyRuntime.current == null) return;
        ((net.minecraft.client.resources.IReloadableResourceManager)net.minecraft.client.Minecraft.getMinecraft()
            .getResourceManager()).registerReloadListener(manager -> LegacyAppearance.reload());
        if (Features.COMMANDS) ClientCommandHandler.instance.registerCommand(new LegacyCommand());
    }

    @Mod.EventHandler public void starting(FMLServerStartingEvent event) {
        if (LegacyRuntime.current == null) {
            try {
                net.minecraft.server.MinecraftServer server = event.getServer();
                LegacyHooks.checkOffline(LegacyPlatform.savePath(server, LegacyBindings.overworld(server)));
            } catch (java.io.IOException | RuntimeException failure) {
                System.err.println("[Epoch Nexus] [Error] " + failure);
                if (!LegacyStartup.refuse(event.getServer(),cpw.mods.fml.common.StartupQuery::abort))
                    throw new IllegalStateException(failure);
            }
            return;
        }
        if (Features.FEEDBACK_SOUND || Features.FEEDBACK_EVENT) bind(Hook.FEEDBACK,"LegacyNative.feedbackExclusion");
        else Hook.FEEDBACK.disabled();
        bind(Hook.PICK_ITEM, "LegacyTerrainAccess.pickItem");
        bind(Hook.MUTATION, "LegacyTerrainAccess.placeBlock");
        bind(Hook.LIGHT_TRACKING, "LegacyTerrainAccess.lightChanged");
        bind(Hook.BLOCK_TICK, "LegacyNative.scheduled");
        bind(Hook.TILE_TICK, "LegacyNative.tile");
        bind(Hook.TILE_LOOKUP, "LegacyTerrainAccess.tile");
        bind(Hook.CONTAINER, "LegacyTerrainAccess.nativeDevice");
        bind(Hook.ENTITY_TICK, "LegacyHooks.entity");
        bind(Hook.RENDER, "LegacyHooks.drawWorld");
        LegacyStartup.attach(event.getServer(), cpw.mods.fml.common.StartupQuery::abort,LegacyGeneration::tick);
    }

    private static void bind(Hook hook, String name) {
        if (com.nobodiiiii.nexus.hooks.LegacyTransformer.injected(name)) hook.bound(true);
    }

    @Mod.EventHandler public void stopping(FMLServerStoppingEvent event) {
        if (LegacyRuntime.current != null) LegacyRuntime.current.stop();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void fov(net.minecraftforge.client.event.FOVUpdateEvent event) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (event.entity == LegacyBindings.clientPlayer(runtime.mc)) event.newfov = runtime.frames.scaleFov(event.newfov);
    }

    @SubscribeEvent public void placement(net.minecraftforge.event.world.BlockEvent.PlaceEvent event) {
        LegacyBox box = LegacyHooks.box(event.world);
        if (box != null && box.cells.failed()) event.setCanceled(true);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void detonate(net.minecraftforge.event.world.ExplosionEvent.Detonate event) {
        LegacyBox box = LegacyHooks.box(event.world);
        if (box == null || box.archived()) return;
        int x = net.minecraft.util.MathHelper.floor_double(event.explosion.explosionX);
        int y = net.minecraft.util.MathHelper.floor_double(event.explosion.explosionY);
        int z = net.minecraft.util.MathHelper.floor_double(event.explosion.explosionZ);
        if (!box.permits(x, y, z)) event.getAffectedBlocks().clear();
        else event.getAffectedBlocks().removeIf(pos -> !box.permits(pos.chunkPosX, pos.chunkPosY, pos.chunkPosZ));
    }

    @SubscribeEvent public void pickup(net.minecraftforge.event.entity.player.EntityItemPickupEvent event) {
        if (LegacyHooks.rejectPickup(event.entityPlayer, event.item)) event.setCanceled(true);
    }

    @SubscribeEvent public void login(PlayerEvent.PlayerLoggedInEvent event) {
        LegacyWorld world = LegacyRuntime.current.server;
        if (world == null || world.guest || world.ended || Thread.currentThread() != world.thread
                || LegacyBindings.world(event.player) == world.level
                || !event.player.getCommandSenderName().equals(world.server.getServerOwner())) return;
        LegacyBox box = world.box;
        if (box != null && !box.archived()) {
            box.outsideLogin = event.player.getUniqueID();
            ZoneEntry.close(world.server);
        }
    }

    @SubscribeEvent public void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        LegacyRuntime.current.logout(event.player);
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void opening(GuiOpenEvent event) {
        LegacyRuntime.current.opening(event, event.gui);
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void opened(GuiOpenEvent event) {
        LegacyRuntime.current.opened(event, event.gui);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void hotbar(RenderGameOverlayEvent.Pre event) {
        if (event.type == RenderGameOverlayEvent.ElementType.HOTBAR && LegacyRuntime.current.frames.beginHotbar())
            event.setCanceled(true);
    }
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void hotbarDrawn(RenderGameOverlayEvent.Post event) {
        if (event.type == RenderGameOverlayEvent.ElementType.HOTBAR) LegacyRuntime.current.frames.endHotbar();
        if (event.type == RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.startUseHud();
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void hudDrawn(RenderGameOverlayEvent.Post event) {
        if (event.type == RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.endMenu();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void startMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (Features.MENU) LegacyRuntime.current.frames.startMenu();
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void endMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Post event) {
        if (Features.MENU) LegacyRuntime.current.frames.endMenu();
    }

    @SubscribeEvent public void audio(net.minecraftforge.client.event.sound.PlaySoundEvent17 event) {
        if (event.result==null) return;
        if (!LegacyRuntime.current.audio.allow(event.result,event.category == net.minecraft.client.audio.SoundCategory.MUSIC
            || event.category == net.minecraft.client.audio.SoundCategory.WEATHER
            || event.category == net.minecraft.client.audio.SoundCategory.AMBIENT)) event.result = null;
        else if (LegacyHeldUse.dispatching()) ZoneHeldUse.played(null,event.result.getPositionedSoundLocation(),
            event.result.getXPosF(),event.result.getYPosF(),event.result.getZPosF());
    }
    @SubscribeEvent public void wheel(net.minecraftforge.client.event.MouseEvent event) {
        if (Features.AREA_TUNER && LegacyRuntime.current.input.wheel(event.dwheel)) event.setCanceled(true);
    }
    // Packs can replace rightClickMouse after the coremod runs. Route the same use
    // edge for tuners and cross-version placement only if the direct hook was not installed.
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void useItem(net.minecraftforge.client.event.MouseEvent event) {
        if (com.nobodiiiii.nexus.hooks.LegacyTransformer.injected("LegacyHooks.click")) return;
        if (!event.buttonstate || event.button < 0) return;
        net.minecraft.client.Minecraft mc = LegacyRuntime.current.mc;
        if (mc.currentScreen != null || mc.thePlayer == null || mc.thePlayer.isUsingItem()
                || event.button - 100 != mc.gameSettings.keyBindUseItem.getKeyCode()) return;
        if (LegacyHooks.click(false)) event.setCanceled(true);
    }
    public static final class InventoryEvents {
        private static WeakReference<List<GuiButton>> buttons = new WeakReference<>(null);
        private static boolean blockedPress;

        @SuppressWarnings("unchecked")
        @SubscribeEvent public void inventory(GuiScreenEvent.InitGuiEvent.Post event) {
            if (event.gui != LegacyRuntime.current.mc.currentScreen) return;
            blockedPress = false;
            int before = event.buttonList.size();
            LegacyRuntime.current.input.inventoryButtons(event.gui, event.buttonList::add);
            buttons = new WeakReference<>(event.buttonList.size() == before ? null : event.buttonList);
        }
        @SubscribeEvent public void switchInventory(GuiScreenEvent.ActionPerformedEvent.Pre event) {
            if (LegacyRuntime.current.input.inventoryButton(event.gui,event.button)) event.setCanceled(true);
        }
        private static LegacyInventoryTab at(GuiScreen gui, int x, int y) {
            List<GuiButton> list = buttons.get();
            if (list != null) for (GuiButton button : list)
                if (button instanceof LegacyInventoryTab && ((LegacyInventoryTab)button).contains(gui, x, y))
                    return (LegacyInventoryTab)button;
            return null;
        }
        @SubscribeEvent public void tooltip(GuiScreenEvent.DrawScreenEvent.Post event) {
            LegacyInventoryTab tab = at(event.gui, event.mouseX, event.mouseY);
            if (tab != null) tab.tooltip(event.mouseX,event.mouseY);
        }
        // GuiContainer continues into slot handling after ActionPerformedEvent.Pre.
        static boolean cursorClick(GuiScreen screen) {
            if (buttons.get() == null || LegacyScreenEvents.getEventButton() != 0) return false;
            if (!LegacyScreenEvents.getEventButtonState()) {
                boolean blocked = blockedPress;
                blockedPress = false;
                return blocked;
            }
            blockedPress = false;
            LegacyRuntime runtime = LegacyRuntime.current;
            if (runtime.mc.thePlayer == null) return false;
            int x = LegacyScreenEvents.getEventX() * screen.width / runtime.mc.displayWidth;
            int y = screen.height - LegacyScreenEvents.getEventY() * screen.height / runtime.mc.displayHeight - 1;
            LegacyInventoryTab tab = at(screen, x, y);
            if (tab == null || !tab.selected() && LegacyStacks.empty(runtime.mc.thePlayer.inventory.getItemStack())) return false;
            blockedPress = runtime.input.inventoryButton(screen, tab);
            return blockedPress;
        }
    }

    @SubscribeEvent public void server(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) LegacyGeneration.tick();
        else LegacyRuntime.current.serverTick();
    }
    @SubscribeEvent public void worldUnload(net.minecraftforge.event.world.WorldEvent.Unload event) {
        LegacyGeneration.close(event.world);
    }
    @SubscribeEvent public void client(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) LegacyRuntime.current.clientTick();
        else {
            LegacyRuntime.current.checkMovement();
            if (LegacyBindings.hasLevel(LegacyRuntime.current.mc)) LegacyAppearance.tick();
        }
    }
    @SubscribeEvent public void render(TickEvent.RenderTickEvent event) {
        LegacyFrames frames = LegacyRuntime.current.frames;
        if (event.phase == TickEvent.Phase.START) {
            frames.begin(event.renderTickTime);
            if (!WorldAccess.zonePlayerAttached()) observerVignette = false;
            else if (WorldAccess.zoneObserver()) observerVignette = true;
        } else frames.end();
    }
    private LegacyRays.OutlinedHit highlight;
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void highlight(net.minecraftforge.client.event.DrawBlockHighlightEvent event) {
        if (event.subID!=0) return;
        if (LegacyRuntime.current.frames.supplyingScene() || event.target instanceof LegacyRays.ProjectedHit) {
            event.setCanceled(true);
            return;
        }
        if (!(event.target instanceof LegacyRays.OutlinedHit)) return;
        LegacyRays.OutlinedHit hit=(LegacyRays.OutlinedHit)event.target;
        highlight=hit.outline.isEmpty() ? null : hit;
        event.setCanceled(true);
    }
    @SubscribeEvent public void world(RenderWorldLastEvent event) {
        LegacyRuntime runtime = LegacyRuntime.current;
        runtime.frames.world(event.partialTicks);
        LegacyRays.OutlinedHit hit=highlight;
        highlight=null;
        if (hit!=null && hit==runtime.mc.objectMouseOver) {
            try { LegacyRayOutline.draw(hit,runtime.frames.outlineCamera()); }
            catch (RuntimeException | LinkageError failure) {
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_OUTLINE_FAILED.hit();
                runtime.error("spaceOutlineError",failure);
            }
        }
        // The hidden HUD may have adapted to the previous observer's unlit
        // position. Seed once before the first local HUD, then let vanilla adapt.
        if (!observerVignette || WorldAccess.zoneObserver() || runtime.frames.camera() == null) return;
        net.minecraft.client.Minecraft mc = runtime.mc;
        if (mc.thePlayer == null || !LegacyBindings.inOverworld(mc)
                || !mc.theWorld.getChunkFromBlockCoords(net.minecraft.util.MathHelper.floor_double(mc.thePlayer.posX),
                    net.minecraft.util.MathHelper.floor_double(mc.thePlayer.posZ)).isChunkLoaded) return;
        float light = mc.thePlayer.getBrightness(event.partialTicks);
        if (Float.isFinite(light)) mc.ingameGUI.prevVignetteBrightness = Math.max(0, Math.min(1, 1 - light));
        observerVignette = false;
    }
    @SubscribeEvent public void resident(ChunkEvent.Load event) {
        net.minecraft.world.chunk.Chunk chunk = event.getChunk();
        if (chunk.worldObj instanceof net.minecraft.world.WorldServer) {
            LegacyTerrainIndex.occupied(chunk.worldObj,chunk.xPosition,chunk.zPosition);
            ZoneWorld.loaded(chunk.worldObj,chunk,chunk.xPosition,chunk.zPosition,0,16);
        } else if (chunk.worldObj.isRemote) LegacySpaceClient.loaded(chunk);
    }
    @SubscribeEvent public void watch(ChunkWatchEvent.Watch event) {
        ResidentColumns.watch(event.player.worldObj,event.player,event.chunk.chunkXPos,event.chunk.chunkZPos,true);
    }
    @SubscribeEvent public void chunkUnload(ChunkEvent.Unload event) {
        net.minecraft.world.chunk.Chunk chunk = event.getChunk();
        ZoneWorld.unload(chunk.worldObj,chunk,chunk.xPosition,chunk.zPosition);
    }
    @SubscribeEvent public void chunkLoad(ChunkDataEvent.Load event) {
        LegacyReceipts.load(event.getChunk(), event.getData());
    }
    @SubscribeEvent public void worldSaved(net.minecraftforge.event.world.WorldEvent.Save event) {
        LegacyHooks.worldSaved(event.world);
    }

    @SubscribeEvent public void chunkSave(ChunkDataEvent.Save event) {
        LegacyOptics.sanitizeSavedLight(event.getChunk(),event.getData());
        LegacyReceipts.save(event.getChunk(), event.getData());
    }
}
