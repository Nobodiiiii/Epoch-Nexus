package com.nobodiiiii.nexus;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.*;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.world.ChunkDataEvent;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.ChunkWatchEvent;
import net.minecraftforge.eventbus.api.*;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.event.server.*;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.client.audio.ISound;
import net.minecraft.util.SoundCategory;

@Mod(ModIdentity.ID)
public final class NexusMod {
    private LegacyRays.OutlinedHit highlight;

    public NexusMod() {
        if (FMLEnvironment.dist != Dist.CLIENT) return;
        // Forge 36 coremods use only ASM. Bind before LegacyContent initializes its registry entries.
        Features.Bootstrap.bind(net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get());
        IEventBus mod = FMLJavaModLoadingContext.get().getModEventBus();
        mod.register(new LegacyContent());
        mod.addListener(this::setup);
    }
    private void setup(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            if (!Features.SESSION) {
                MinecraftForge.EVENT_BUS.addListener(this::offline);
                return;
            }
            // ModLauncher can expose a virtual CodeSource. Use the resolved mod
            // file for the runtime identity before LegacyRuntime reads it.
            com.nobodiiiii.nexus.bridge.ProjectionCache.archive(LegacyRuntime.class, () ->
                net.minecraftforge.fml.ModList.get().getModFileById(ModIdentity.ID).getFile().getFilePath());
            try { LegacyRuntime.initialize(); }
            catch (LegacyRuntime.BridgeUnavailable unavailable) {
                com.nobodiiiii.nexus.bridge.NexusLog.ERROR.log(unavailable.getMessage()
                    + ". Cross-instance sessions disabled. Only worlds without active mounts can open.");
                MinecraftForge.EVENT_BUS.addListener(this::offline);
                return;
            }
            if (Features.HOTKEY) {
                LegacyContent.PANEL = new net.minecraft.client.settings.KeyBinding("key.epoch_nexus.open",
                    org.lwjgl.glfw.GLFW.GLFW_KEY_X,"key.categories.epoch_nexus");
                net.minecraftforge.fml.client.registry.ClientRegistry.registerKeyBinding(LegacyContent.PANEL);
            }
            if (Features.ITEM_APPEARANCE) LegacyItemIcons.listen();
            MinecraftForge.EVENT_BUS.register(this);
        });
    }
    private void offline(FMLServerStartingEvent event) {
        try {
            LegacyHooks.checkOffline(LegacyPlatform.savePath(event.getServer(),LegacyBindings.overworld(event.getServer())));
        } catch (java.io.IOException denied) {
            throw new IllegalStateException("Cannot open an attached world with sessions disabled",denied);
        }
    }

    @SubscribeEvent public void chat(ClientChatEvent event) {
        if (!Features.COMMANDS) return;
        String command = event.getMessage().trim();
        String prefix = "/" + ModIdentity.ID;
        if (!command.equals(prefix) && !command.startsWith(prefix + " ")) return;
        event.setCanceled(true);
        String args = command.substring(prefix.length()).trim();
        LegacyCommands.execute(LegacyRuntime.current,args.isEmpty() ? new String[0] : args.split("\\s+"));
    }

    @SubscribeEvent public void starting(FMLServerStartingEvent event) {
        if (LegacyRuntime.current != null) {
            LegacyRuntime.current.start(event.getServer());
            LegacyGeneration.tick();
        }
    }
    @SubscribeEvent public void stopping(FMLServerStoppingEvent event) {
        SpaceTracking.stopped();
        if (LegacyRuntime.current != null) LegacyRuntime.current.stop();
    }
    @SubscribeEvent public void unloading(net.minecraftforge.event.world.WorldEvent.Unload event) {
        if (event.getWorld() instanceof net.minecraft.client.world.ClientWorld) SpaceClient.close(event.getWorld());
        else LegacyGeneration.close(event.getWorld());
    }

    @SubscribeEvent public void placement(net.minecraftforge.event.world.BlockEvent.EntityPlaceEvent event) {
        LegacyBox box = LegacyHooks.box(event.getWorld());
        if (box != null && box.cells.failed()) event.setCanceled(true);
    }

    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void fov(FOVUpdateEvent event) {
        LegacyRuntime runtime=LegacyRuntime.current;
        if (event.getEntity()==runtime.mc.player) event.setNewfov(runtime.frames.scaleFov(event.getNewfov()));
    }

    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void detonate(net.minecraftforge.event.world.ExplosionEvent.Detonate event) {
        LegacyBox box=LegacyHooks.box(event.getWorld());
        if (box==null || box.archived()) return;
        net.minecraft.util.math.BlockPos origin=new net.minecraft.util.math.BlockPos(event.getExplosion().getPosition());
        if (!box.permits(origin.getX(),origin.getY(),origin.getZ())) event.getAffectedBlocks().clear();
        else event.getAffectedBlocks().removeIf(p -> !box.permits(p.getX(),p.getY(),p.getZ()));
    }

    @SubscribeEvent public void login(PlayerEvent.PlayerLoggedInEvent event) {
        LegacyWorld world=LegacyRuntime.current.server;
        if (world==null || world.guest || world.ended || Thread.currentThread()!=world.thread
                || event.getPlayer().level==world.level
                || !event.getPlayer().getGameProfile().getName().equals(world.server.getSingleplayerName())) return;
        LegacyBox box=world.box;
        if (box!=null && !box.archived()) {
            box.outsideLogin=event.getPlayer().getUUID();
            ZoneEntry.close(world.server);
        }
    }

    @SubscribeEvent public void pickup(net.minecraftforge.event.entity.player.EntityItemPickupEvent event) {
        if (LegacyHooks.rejectPickup(event.getPlayer(), event.getItem())) event.setCanceled(true);
    }

    @SubscribeEvent public void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        LegacyRuntime.current.logout(event.getPlayer());
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void opening(GuiOpenEvent event) {
        LegacyRuntime.current.opening(event, event.getGui());
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void opened(GuiOpenEvent event) {
        LegacyRuntime.current.opened(event, event.getGui());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void hotbar(RenderGameOverlayEvent.Pre event) {
        if (!Features.MENU) return;
        if (event.getType() == RenderGameOverlayEvent.ElementType.HOTBAR && LegacyRuntime.current.frames.beginHotbar())
            event.setCanceled(true);
    }
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void hotbarDrawn(RenderGameOverlayEvent.Post event) {
        if (!Features.MENU) return;
        if (event.getType() == RenderGameOverlayEvent.ElementType.HOTBAR) LegacyRuntime.current.frames.endHotbar();
        if (Features.USE_HUD && event.getType()==RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.startUseHud();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void hudDrawn(RenderGameOverlayEvent.Post event) {
        if (!Features.MENU) return;
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL) LegacyRuntime.current.frames.endMenu();
    }
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void startMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (!Features.MENU) return;
        LegacyRuntime.current.frames.startMenu();
    }
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void endMenu(net.minecraftforge.client.event.GuiScreenEvent.DrawScreenEvent.Post event) {
        if (!Features.MENU) return;
        LegacyRuntime.current.frames.endMenu();
    }

    @SubscribeEvent public void audio(net.minecraftforge.client.event.sound.PlaySoundEvent event) {
        ISound sound = event.getResultSound();
        if (sound==null) return;
        SoundCategory category=sound.getSource();
        boolean background=category==SoundCategory.MUSIC || category==SoundCategory.WEATHER || category==SoundCategory.AMBIENT;
        if (!LegacyRuntime.current.audio.allow(sound,background)) event.setResultSound(null);
        else if (LegacyHeldUse.dispatching())
            ZoneHeldUse.played(category,sound.getLocation(),sound.getX(),sound.getY(),sound.getZ());
    }
    @SubscribeEvent public void wheel(InputEvent.MouseScrollEvent event) {
        if (Features.AREA_TUNER && LegacyRuntime.current.input.wheel((int)Math.round(120 * event.getScrollDelta()))) event.setCanceled(true);
    }
    @SubscribeEvent public void inventory(GuiScreenEvent.InitGuiEvent.Post event) {
        if (Features.LEGACY_INVENTORY || Features.HANDOFF_MANUAL) LegacyRuntime.current.input.inventoryButtons(event.getGui(),event::addWidget);
    }
    @SubscribeEvent public void tabReleased(GuiScreenEvent.MouseReleasedEvent.Pre event) {
        if (LegacyInventoryTab.release(event.getGui(),event.getButton())) event.setCanceled(true);
    }
    @SubscribeEvent public void tabTooltip(GuiScreenEvent.DrawScreenEvent.Post event) {
        for (Object child:event.getGui().children()) if (child instanceof LegacyInventoryTab) {
            LegacyInventoryTab tab=(LegacyInventoryTab)child;
            if (tab.isMouseOver(event.getMouseX(),event.getMouseY())) {
                event.getGui().renderTooltip(event.getMatrixStack(),tab.getMessage(),event.getMouseX(),event.getMouseY());
                return;
            }
        }
    }

    @SubscribeEvent public void server(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) LegacyGeneration.tick();
        else LegacyRuntime.current.serverTick();
    }
    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void spaceTracking(TickEvent.ServerTickEvent event) {
        if (event.phase==TickEvent.Phase.END) SpaceTracking.tick();
    }
    @SubscribeEvent public void client(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            LegacyView.restoreEye();
            LegacyRuntime.current.clientTick();
            LegacyView.observe(false);
        }
        else {
            LegacyRuntime.current.checkMovement();
            LegacyView.observe(true);
            if (LegacyBindings.hasLevel(LegacyRuntime.current.mc)) LegacyAppearance.tick();
        }
    }
    @SubscribeEvent public void render(TickEvent.RenderTickEvent event) {
        LegacyFrames frames = LegacyRuntime.current.frames;
        if (event.phase == TickEvent.Phase.START) {
            highlight=null;
            frames.begin(event.renderTickTime);
        }
        else {
            try { frames.end(); }
            finally { LegacyView.restoreEye(); }
        }
    }
    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void highlight(DrawHighlightEvent.HighlightBlock event) {
        if (LegacyRuntime.current.frames.supplyingScene() || event.getTarget() instanceof LegacyRays.ProjectedHit) {
            event.setCanceled(true);
            return;
        }
        if (!(event.getTarget() instanceof LegacyRays.OutlinedHit)) return;
        LegacyRays.OutlinedHit hit=(LegacyRays.OutlinedHit)event.getTarget();
        highlight=hit.outline.isEmpty() ? null : hit;
        event.setCanceled(true);
    }

    @SubscribeEvent public void world(RenderWorldLastEvent event) {
        LegacyView.world(event);
        LegacyRays.OutlinedHit hit=highlight;
        highlight=null;
        LegacyRuntime runtime=LegacyRuntime.current;
        if (hit!=null && hit==runtime.mc.hitResult) {
            try { LegacyRayOutline.draw(hit,runtime.frames.outlineCamera()); }
            catch (RuntimeException | LinkageError failure) {
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_OUTLINE_FAILED.hit();
                runtime.error("spaceOutlineError",failure);
            }
        }
    }
    @SubscribeEvent public void resident(ChunkEvent.Load event) {
        if (!(event.getChunk() instanceof Chunk)) return;
        Chunk chunk = (Chunk)event.getChunk();
        if (chunk.getLevel() instanceof net.minecraft.world.server.ServerWorld)
            ZoneWorld.loaded(chunk.getLevel(),chunk,chunk.getPos().x,chunk.getPos().z,0,16);
    }
    @SubscribeEvent public void chunkUnload(ChunkEvent.Unload event) {
        if (!(event.getChunk() instanceof Chunk)) return;
        Chunk chunk = (Chunk)event.getChunk();
        ZoneWorld.unload(chunk.getLevel(),chunk,chunk.getPos().x,chunk.getPos().z);
    }
    @SubscribeEvent public void watch(ChunkWatchEvent.Watch event) {
        ResidentColumns.watch(event.getWorld(),event.getPlayer(),event.getPos().x,event.getPos().z,true);
    }
    @SubscribeEvent public void unwatch(ChunkWatchEvent.UnWatch event) {
        ResidentColumns.watch(event.getWorld(),event.getPlayer(),event.getPos().x,event.getPos().z,false);
    }
    @SubscribeEvent public void chunkLoad(ChunkDataEvent.Load event) {
        if (event.getChunk() instanceof Chunk) LegacyReceipts.load((Chunk)event.getChunk(), event.getData());
    }
    @SubscribeEvent public void worldSaved(net.minecraftforge.event.world.WorldEvent.Save event) {
        LegacyHooks.worldSaved(event.getWorld());
    }

    @SubscribeEvent public void chunkSave(ChunkDataEvent.Save event) {
        if (event.getChunk() instanceof Chunk) {
            Chunk chunk=(Chunk)event.getChunk();
            LegacyOptics.sanitizeSavedLight(chunk,event.getData());
            LegacyReceipts.save(chunk,event.getData());
        }
    }
}
