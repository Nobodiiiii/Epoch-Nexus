package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.*;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkDataEvent;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.ChunkWatchEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.client.event.DrawBlockHighlightEvent;
import java.lang.ref.WeakReference;
import java.util.List;

@Mod(modid = ModIdentity.ID, name = "Epoch Nexus", version = LegacyBuild.RELEASE,
    acceptedMinecraftVersions = "[1.12.2]", acceptableRemoteVersions = "*",
    clientSideOnly = true, dependencies = "required-after:forge@[14.23.5.2860,)")
public final class LegacyNexus {
    static LegacyNexus mod;
    private LegacyRays.OutlinedHit highlight;

    @Mod.EventHandler public void preInit(FMLPreInitializationEvent event) {
        if (!event.getSide().isClient()) return;
        mod = this;
        LegacyContent.register();
        if (!Features.SESSION) return;
        try { LegacyRuntime.initialize(); }
        catch (LegacyRuntime.BridgeUnavailable unavailable) {
            // No process verification means no relay registration or session callbacks.
            com.nobodiiiii.nexus.bridge.NexusLog.ERROR.log(unavailable.getMessage()
                + ". Cross-instance sessions disabled. Only worlds without active mounts can open.");
            return;
        }
        LegacyTickets.register(this,location->{
            ChunkPos pos=(ChunkPos)location;
            return pos.x < -ChunkKey.LIMIT || pos.x >= ChunkKey.LIMIT || pos.z < -ChunkKey.LIMIT || pos.z >= ChunkKey.LIMIT
                ? null : new ChunkKey(pos.x,pos.z);
        });
        MinecraftForge.EVENT_BUS.register(this);
        if (Features.MENU) MinecraftForge.EVENT_BUS.register(new MenuEvents());
        if (Features.AREA_TUNER) MinecraftForge.EVENT_BUS.register(new TunerEvents());
        if (Features.HANDOFF_MANUAL || Features.LEGACY_INVENTORY) MinecraftForge.EVENT_BUS.register(new InventoryEvents());
    }

    @Mod.EventHandler public void init(FMLInitializationEvent event) {
        if (!event.getSide().isClient()) return;
        LegacyContent.init();
        if (LegacyRuntime.current == null) return;
        com.nobodiiiii.nexus.hooks.LegacyTransformer.requireEventTurns(LegacyNexus.class.getClassLoader());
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
                if (!LegacyStartup.refuse(event.getServer(),net.minecraftforge.fml.common.StartupQuery::abort))
                    throw new IllegalStateException(failure);
            }
            return;
        }
        // LaunchWrapper can still load additional classes, so absence here means unchecked.
        bind(Hook.MUTATION, "LegacyNative.write");
        bind(Hook.PICK_ITEM, "LegacyTerrainAccess.pickItem");
        bind(Hook.LIGHT_TRACKING, "LegacyTerrainAccess.lightChanged");
        if (Features.FEEDBACK_EVENT || Features.FEEDBACK_SOUND) bind(Hook.FEEDBACK, "LegacyNative.feedbackExclusion");
        else Hook.FEEDBACK.disabled();
        bind(Hook.BLOCK_TICK, "LegacyNative.scheduled");
        bind(Hook.TILE_TICK, "LegacyNative.tile");
        bind(Hook.TILE_LOOKUP, "LegacyTerrainAccess.tile");
        bind(Hook.CONTAINER, "LegacyTerrainAccess.nativeDevice");
        bind(Hook.ENTITY_TICK, "LegacyHooks.entity");
        bind(Hook.RENDER, "LegacyHooks.drawWorld");
        LegacyStartup.attach(event.getServer(), net.minecraftforge.fml.common.StartupQuery::abort,LegacyGeneration::tick);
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
        if (event.getEntity() == LegacyBindings.clientPlayer(runtime.mc)) event.setNewfov(runtime.frames.scaleFov(event.getNewfov()));
    }

    @SubscribeEvent public void placement(net.minecraftforge.event.world.BlockEvent.EntityPlaceEvent event) {
        LegacyBox box = LegacyHooks.box(event.getWorld());
        if (box != null && box.cells.failed()) event.setCanceled(true);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void detonate(net.minecraftforge.event.world.ExplosionEvent.Detonate event) {
        LegacyBox box = LegacyHooks.box(event.getWorld());
        if (box == null || box.archived()) return;
        net.minecraft.util.math.BlockPos origin = new net.minecraft.util.math.BlockPos(event.getExplosion().getPosition());
        if (!box.permits(origin.getX(), origin.getY(), origin.getZ())) event.getAffectedBlocks().clear();
        else event.getAffectedBlocks().removeIf(pos -> !box.permits(pos.getX(), pos.getY(), pos.getZ()));
    }

    @SubscribeEvent public void pickup(net.minecraftforge.event.entity.player.EntityItemPickupEvent event) {
        if (LegacyHooks.rejectPickup(event.getEntityPlayer(), event.getItem())) event.setCanceled(true);
    }

    @SubscribeEvent public void login(PlayerEvent.PlayerLoggedInEvent event) {
        LegacyWorld world = LegacyRuntime.current.server;
        if (world == null || world.guest || world.ended || Thread.currentThread() != world.thread
                || LegacyBindings.world(event.player) == world.level || !event.player.getName().equals(world.server.getServerOwner())) return;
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
        LegacyRuntime.current.opening(event, event.getGui());
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void opened(GuiOpenEvent event) {
        LegacyRuntime.current.opened(event, event.getGui());
    }

    public static final class MenuEvents {
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void hotbar(RenderGameOverlayEvent.Pre event) {
            if (event.getType() == RenderGameOverlayEvent.ElementType.HOTBAR && LegacyRuntime.current.frames.beginHotbar())
                event.setCanceled(true);
        }
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void hotbarDrawn(RenderGameOverlayEvent.Post event) {
            if (event.getType() == RenderGameOverlayEvent.ElementType.HOTBAR) LegacyRuntime.current.frames.endHotbar();
            if (Features.USE_HUD && event.getType() == RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.startUseHud();
        }
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void hudDrawn(RenderGameOverlayEvent.Post event) {
            if (event.getType() == RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.endMenu();
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void startMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Pre event) {
            LegacyRuntime.current.frames.startMenu();
        }
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void endMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Post event) {
            LegacyRuntime.current.frames.endMenu();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void audio(net.minecraftforge.client.event.sound.PlaySoundEvent event) {
        net.minecraft.client.audio.ISound sound = event.getResultSound();
        if (sound == null) return;
        net.minecraft.util.SoundCategory category = sound.getCategory();
        boolean background = category == net.minecraft.util.SoundCategory.MUSIC
            || category == net.minecraft.util.SoundCategory.WEATHER
            || category == net.minecraft.util.SoundCategory.AMBIENT;
        if (!LegacyRuntime.current.audio.allow(sound, background)) event.setResultSound(null);
        else if (LegacyHeldUse.dispatching())
            ZoneHeldUse.played(category,sound.getSoundLocation(),sound.getXPosF(),sound.getYPosF(),sound.getZPosF());
    }
    public static final class TunerEvents {
        @SubscribeEvent public void wheel(net.minecraftforge.client.event.MouseEvent event) {
            if (LegacyRuntime.current.input.wheel(event.getDwheel())) event.setCanceled(true);
        }
    }
    public static final class InventoryEvents {
        private static WeakReference<List<GuiButton>> buttons = new WeakReference<>(null);
        private static boolean blockedPress;

        @SubscribeEvent public void inventory(GuiScreenEvent.InitGuiEvent.Post event) {
            if (event.getGui() != LegacyRuntime.current.mc.currentScreen) return;
            blockedPress = false;
            int before = event.getButtonList().size();
            LegacyRuntime.current.input.inventoryButtons(event.getGui(), event.getButtonList()::add);
            buttons = new WeakReference<>(event.getButtonList().size() == before ? null : event.getButtonList());
        }
        @SubscribeEvent public void switchInventory(GuiScreenEvent.ActionPerformedEvent.Pre event) {
            if (LegacyRuntime.current.input.inventoryButton(event.getGui(),event.getButton())) event.setCanceled(true);
        }
        private static LegacyInventoryTab at(GuiScreen gui, int x, int y) {
            List<GuiButton> list = buttons.get();
            if (list != null) for (GuiButton button : list)
                if (button instanceof LegacyInventoryTab && ((LegacyInventoryTab)button).contains(gui, x, y))
                    return (LegacyInventoryTab)button;
            return null;
        }
        @SubscribeEvent public void tooltip(GuiScreenEvent.DrawScreenEvent.Post event) {
            LegacyInventoryTab tab = at(event.getGui(), event.getMouseX(), event.getMouseY());
            if (tab != null) event.getGui().drawHoveringText(tab.displayString, event.getMouseX(), event.getMouseY());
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
            if (runtime.mc.player == null) return false;
            int x = LegacyScreenEvents.getEventX() * screen.width / runtime.mc.displayWidth;
            int y = screen.height - LegacyScreenEvents.getEventY() * screen.height / runtime.mc.displayHeight - 1;
            LegacyInventoryTab tab = at(screen, x, y);
            if (tab == null || !tab.selected() && runtime.mc.player.inventory.getItemStack().isEmpty()) return false;
            blockedPress = runtime.input.inventoryButton(screen, tab);
            return blockedPress;
        }
        @SubscribeEvent public void cursor(GuiScreenEvent.MouseInputEvent.Pre event) {
            if (cursorClick(event.getGui())) event.setCanceled(true);
        }
    }

    @SubscribeEvent public void server(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) LegacyGeneration.tick();
        else LegacyRuntime.current.serverTick();
    }
    @SubscribeEvent public void worldUnload(net.minecraftforge.event.world.WorldEvent.Unload event) {
        LegacyGeneration.close(event.getWorld());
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
            highlight=null;
            frames.begin(event.renderTickTime);
        }
        else frames.end();
    }
    @SubscribeEvent(priority=EventPriority.LOWEST) public void highlight(DrawBlockHighlightEvent event) {
        if (event.getSubID()!=0) return;
        if (LegacyRuntime.current.frames.supplyingScene()) {
            event.setCanceled(true);
            return;
        }
        if (event.getTarget() instanceof LegacyRays.ProjectedHit) {
            event.setCanceled(true);
            return;
        }
        if (!(event.getTarget() instanceof LegacyRays.OutlinedHit)) return;
        LegacyRays.OutlinedHit hit=(LegacyRays.OutlinedHit)event.getTarget();
        highlight=hit.outline.isEmpty() ? null : hit;
        event.setCanceled(true);
    }
    @SubscribeEvent public void world(RenderWorldLastEvent event) {
        LegacyRuntime runtime=LegacyRuntime.current;
        runtime.frames.world(event.getPartialTicks(), true);
        LegacyRays.OutlinedHit hit=highlight;
        highlight=null;
        if (hit!=null && hit==runtime.mc.objectMouseOver) {
            try { LegacyRayOutline.draw(hit,runtime.frames.outlineCamera()); }
            catch (RuntimeException | LinkageError failure) {
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_OUTLINE_FAILED.hit();
                runtime.error("spaceOutlineError",failure);
            }
        }
    }
    @SubscribeEvent public void resident(ChunkEvent.Load event) {
        net.minecraft.world.chunk.Chunk chunk = event.getChunk();
        if (chunk.getWorld() instanceof net.minecraft.world.WorldServer) {
            LegacyTerrainIndex.occupied(chunk.getWorld(),chunk.x,chunk.z);
            ZoneWorld.loaded(chunk.getWorld(),chunk,chunk.x,chunk.z,0,16);
        } else if (chunk.getWorld().isRemote) LegacySpaceClient.loaded(chunk);
    }
    @SubscribeEvent public void chunkUnload(ChunkEvent.Unload event) {
        net.minecraft.world.chunk.Chunk chunk = event.getChunk();
        ZoneWorld.unload(chunk.getWorld(),chunk,chunk.x,chunk.z);
    }
    @SubscribeEvent public void watch(ChunkWatchEvent.Watch event) {
        track(event,true);
    }
    @SubscribeEvent public void unwatch(ChunkWatchEvent.UnWatch event) {
        track(event,false);
    }
    private static void track(ChunkWatchEvent event,boolean add) {
        // The player's dimension may already differ from the chunk's on removal.
        net.minecraft.world.chunk.Chunk chunk=event.getChunkInstance();
        if (chunk!=null) ResidentColumns.watch(chunk.getWorld(),event.getPlayer(),chunk.x,chunk.z,add);
    }
    @SubscribeEvent public void chunkLoad(ChunkDataEvent.Load event) {
        LegacyReceipts.load(event.getChunk(), event.getData());
    }
    @SubscribeEvent public void worldSaved(net.minecraftforge.event.world.WorldEvent.Save event) {
        LegacyHooks.worldSaved(event.getWorld());
    }

    @SubscribeEvent public void chunkSave(ChunkDataEvent.Save event) {
        LegacyReceipts.save(event.getChunk(), event.getData());
        LegacyOptics.sanitizeSavedLight(event.getChunk(), event.getData());
    }
}
