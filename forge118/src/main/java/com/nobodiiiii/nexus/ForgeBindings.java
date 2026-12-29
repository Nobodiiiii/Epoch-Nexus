package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.*;
import static net.minecraftforge.client.gui.ForgeIngameGui.*;

/** API differences at the Forge boundary. Gameplay and command handling live in Nexus. */
final class ForgeBindings {
  static final String VERSION = "1.18.2";

  static net.minecraft.world.entity.Entity clipActor(net.minecraft.world.entity.Entity actor) { return actor; }
  static Class<?> commandPacket() { return net.minecraft.network.protocol.game.ServerboundChatPacket.class; }
  static void finishDiscard(com.mojang.blaze3d.vertex.BufferBuilder builder) { builder.end(); }

  private static final class NativeHotbar {
    static final java.util.List<net.minecraftforge.client.gui.IIngameOverlay> BASE = java.util.List.of(
        VIGNETTE_ELEMENT, SPYGLASS_ELEMENT, HELMET_ELEMENT, FROSTBITE_ELEMENT, PORTAL_ELEMENT, HOTBAR_ELEMENT,
        CROSSHAIR_ELEMENT, BOSS_HEALTH_ELEMENT, PLAYER_HEALTH_ELEMENT, ARMOR_LEVEL_ELEMENT, FOOD_LEVEL_ELEMENT,
        MOUNT_HEALTH_ELEMENT, AIR_LEVEL_ELEMENT, JUMP_BAR_ELEMENT, EXPERIENCE_BAR_ELEMENT, ITEM_NAME_ELEMENT,
        SLEEP_FADE_ELEMENT, HUD_TEXT_ELEMENT, FPS_GRAPH_ELEMENT, POTION_ICONS_ELEMENT, RECORD_OVERLAY_ELEMENT,
        SUBTITLES_ELEMENT, TITLE_TEXT_ELEMENT, SCOREBOARD_ELEMENT, CHAT_PANEL_ELEMENT, PLAYER_LIST_ELEMENT);
    static final java.lang.reflect.Method RENDER = net.minecraftforge.fml.util.ObfuscationReflectionHelper.findMethod(
        net.minecraft.client.gui.Gui.class, "m_93009_", float.class, com.mojang.blaze3d.vertex.PoseStack.class);

    static void draw(net.minecraftforge.client.event.RenderGameOverlayEvent.Pre event) {
      var gui = (net.minecraftforge.client.gui.ForgeIngameGui) Minecraft.getInstance().gui;
      gui.setupOverlayRenderState(true, false);
      try { RENDER.invoke(gui, event.getPartialTicks(), event.getMatrixStack()); }
      catch (ReflectiveOperationException failure) { throw new IllegalStateException("Native hotbar render failed", failure); }
    }
  }

  static IForgeRegistry<BlockEntityType<?>> blockEntities() {
    return ForgeRegistries.BLOCK_ENTITIES;
  }
  static Item.Properties tuner(boolean enabled) {
    var properties = new Item.Properties().stacksTo(1);
    return enabled ? properties.tab(CreativeModeTab.TAB_TOOLS) : properties;
  }
  static Item unavailableBlock() {
    return new BlockItem(Nexus.UNKNOWN.get(), new Item.Properties().tab(CreativeModeTab.TAB_TOOLS));
  }
  static BlockBehaviour.Properties blockProperties() {
    return BlockBehaviour.Properties.of(net.minecraft.world.level.material.Material.STONE);
  }
  static ServerLevel level(ServerPlayer player) { return player.getLevel(); }
  static ServerLevel dimension(MinecraftServer server, String id) {
    return server.getLevel(net.minecraft.resources.ResourceKey.create(net.minecraft.core.Registry.DIMENSION_REGISTRY,
        new net.minecraft.resources.ResourceLocation(id)));
  }
  static MinecraftServer server(TickEvent.ServerTickEvent event) {
    return net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
  }
  static Component text(String value) {
    return new net.minecraft.network.chat.TextComponent(value);
  }
  static void open(Minecraft mc, String name) {
    mc.loadLevel(name);
  }
  static void ready(MinecraftServer server) {}

  static void spaceLoaded(net.minecraft.world.level.chunk.LevelChunk chunk) {
    MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.world.ChunkEvent.Load(chunk));
  }
  static void spaceUnloaded(net.minecraft.world.level.chunk.LevelChunk chunk) {
    MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.world.ChunkEvent.Unload(chunk));
  }
  static com.mojang.math.Quaternion spaceRotation(float x, float y, float z, float w) {
    return new com.mojang.math.Quaternion(x, y, z, w);
  }
  static java.util.Random spaceRandom() { return new java.util.Random(); }
  private static final class ParticlePosition {
    static final java.lang.reflect.Field X = coordinate("f_107212_"), Y = coordinate("f_107213_"), Z = coordinate("f_107214_");
    static java.lang.reflect.Field coordinate(String id) {
      return net.minecraftforge.fml.util.ObfuscationReflectionHelper.findField(net.minecraft.client.particle.Particle.class, id);
    }
  }
  static net.minecraft.world.phys.Vec3 particlePosition(net.minecraft.client.particle.Particle particle) throws IllegalAccessException {
    return new net.minecraft.world.phys.Vec3(ParticlePosition.X.getDouble(particle), ParticlePosition.Y.getDouble(particle),
        ParticlePosition.Z.getDouble(particle));
  }

  /** Transparent input barrier; world rendering and chunk delivery continue behind it. */
  static final class FreezeScreen extends net.minecraft.client.gui.screens.Screen {
    FreezeScreen() {
      super(new net.minecraft.network.chat.TextComponent("Epoch Nexus handoff"));
    }

    @Override
    public boolean isPauseScreen() {
      return false;
    }

    @Override
    public boolean shouldCloseOnEsc() {
      return false;
    }

    @Override
    public void render(
        com.mojang.blaze3d.vertex.PoseStack graphics, int x, int y, float partial) {}
  }

  ForgeBindings(Nexus entry) {
    IEventBus bus = FMLJavaModLoadingContext.get().getModEventBus();
    Nexus.BLOCKS.register(bus);
    Nexus.ITEMS.register(bus);
    Nexus.ENTITIES.register(bus);
    if (!Features.SESSION) return;
    if (Features.MODELS) bus.addListener(AppearanceClient::itemModels);
    MinecraftForge.EVENT_BUS.register(ClientAudio.class);
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderHandEvent e)->{
      if (WorldAccess.zoneObserver()) {
        e.setCanceled(true);
        return;
      }
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.ScreenOpenEvent e)->{
      Object screen=e.getScreen();
      if (ZoneNativeInput.pending() && (screen instanceof net.minecraft.client.gui.screens.ChatScreen
          || screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen)) {
        e.setCanceled(true);
        return;
      }
      if (!WorldAccess.zoneBoundaryBlocked() && (WorldAccess.zonePlayerAttached() || WorldAccess.zoneProjection() != null)) {
        if (WorldAccess.zoneObserver() && !ZoneCrossInteraction.proxyScreen() && (screen instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
            || screen instanceof net.minecraft.client.gui.screens.ChatScreen)) {
          e.setCanceled(true);
          return;
        }
      }
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderGameOverlayEvent.Pre e)->{
      if (ZoneFramePresenter.capturingUseHud()) {
        if (e instanceof net.minecraftforge.client.event.RenderGameOverlayEvent.PreLayer layer
            && NativeHotbar.BASE.contains(layer.getOverlay())) e.setCanceled(true);
        return;
      }
      if (WorldAccess.zoneObserver() && e.getType() == net.minecraftforge.client.event.RenderGameOverlayEvent.ElementType.ALL) {
        if (!(Minecraft.getInstance().gui instanceof net.minecraftforge.client.gui.ForgeIngameGui)) {
          ZoneRenderSession.diagnostic("zoneHotbarError", "Native ForgeIngameGui is unavailable");
          return;
        }
        ZoneFramePresenter.captureHotbar(() -> NativeHotbar.draw(e));
        e.setCanceled(true);
      } else if (e instanceof net.minecraftforge.client.event.RenderGameOverlayEvent.PreLayer layer
          && layer.getOverlay() == net.minecraftforge.client.gui.ForgeIngameGui.HOTBAR_ELEMENT
          && ZoneFramePresenter.paintHotbar()) e.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST, (net.minecraftforge.client.event.ScreenOpenEvent e) -> {
      if (e.getScreen() != null) ZoneNativeInput.clearHeld();
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.living.LivingEvent.LivingUpdateEvent e) -> {
      if (e.getEntityLiving() instanceof net.minecraft.client.player.LocalPlayer && ZoneNativeInput.holdLocalTick()) e.setCanceled(true);
    });
    HandoffFence.register();
    NexusScreen.registerKey(bus);
    bus.addListener((net.minecraftforge.client.event.RegisterShadersEvent event) -> ZoneRenderCapture.reload());
    bus.addListener((net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent event) -> event.enqueueWork(() ->
        net.minecraft.client.renderer.ItemBlockRenderTypes.setRenderLayer(Nexus.ZONE_PROXY.get(), net.minecraft.client.renderer.RenderType.translucent())));
    MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent e) -> entry.serverTick(server(e), e.phase == TickEvent.Phase.START));
    MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> entry.clientTick(e.phase == TickEvent.Phase.START));
    MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> entry.renderTick(e.phase == TickEvent.Phase.START));
    ZoneNativeCamera.register();
    if (Features.SPACE) {
      MinecraftForge.EVENT_BUS.addListener(SpaceTracking::tick);
      MinecraftForge.EVENT_BUS.addListener(SpaceTracking::stopped);
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.world.WorldEvent.Unload event) -> SpaceClient.close(event.getWorld()));
      ZoneParticleDraw.transform=SpaceClient::particle;
    }
    MinecraftForge.EVENT_BUS.addListener(ZoneBorder::render);
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderLevelStageEvent event) -> {
      if (AppearanceClient.flushTwitchAt(event.getStage())) AppearanceClient.flushAlpha(event.getPoseStack());
    });
    if (Features.OUTLINE) MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.client.event.DrawSelectionEvent.HighlightBlock event) -> {
          if (ZoneRenderCapture.deferProxyOutline(event.getTarget(), event.getCamera())) event.setCanceled(true);
        });
    MinecraftForge.EVENT_BUS.addListener(this::boundaryInput);
    if (Features.AREA_TUNER) MinecraftForge.EVENT_BUS.addListener(this::tunerScroll);
    if (Features.COMMANDS) MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.RegisterCommandsEvent event) -> ZoneCommands.register(event.getDispatcher()));
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) -> {
      if (event.getPlayer() instanceof ServerPlayer player) StreamingWorld.joinZonePlayer(player.getLevel(), player);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.entity.living.LivingSpawnEvent.CheckSpawn event) -> {
          if (!ZoneTicketManager.canSpawn(event.getWorld(), event.getX(), event.getY(), event.getZ()))
            event.setResult(net.minecraftforge.eventbus.api.Event.Result.DENY);
        });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.entity.EntityJoinWorldEvent event) -> {
          if (!ZoneTicketManager.canJoin(event.getWorld(), event.getEntity(), event.loadedFromDisk())) event.setCanceled(true);
        });
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::worldOpened);
    if (Features.HANDOFF_MANUAL || Features.LEGACY_INVENTORY) {
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.ScreenEvent.InitScreenEvent.Post event) ->
        ZoneInventorySwitch.attach(event.getScreen(), event::addListener));
      MinecraftForge.EVENT_BUS.addListener(InventoryTabButton::handleTabRelease);
      MinecraftForge.EVENT_BUS.addListener(InventoryTabButton::drawTooltip);
    }
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.world.PistonEvent.Pre event) -> {
      if (ZoneStructureFence.rejectPiston(event.getWorld(), event.getPos(), event.getDirection(),
              event.getPistonMoveType().isExtend, event::getStructureHelper)) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.world.BlockEvent.EntityPlaceEvent event) -> {
      var changes = event instanceof net.minecraftforge.event.world.BlockEvent.EntityMultiPlaceEvent multiple
          ? multiple.getReplacedBlockSnapshots() : java.util.List.of(event.getBlockSnapshot());
      if (ZoneStructureFence.rejectPlacement(event.getWorld(), changes)) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.living.LivingAttackEvent event) -> {
      if (!ZoneObserverSession.permitsSimulation(event.getEntityLiving())
          || !ZoneTicketManager.acceptsAttack(event.getSource().getDirectEntity(), event.getEntityLiving())) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.AttackEntityEvent event) -> {
      if (event.getPlayer() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.EntityInteract event) -> {
      if (event.getPlayer() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.EntityInteractSpecific event) -> {
      if (event.getPlayer() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.LeftClickBlock event) -> {
      if (event.getWorld() instanceof ServerLevel level && !ZoneTicketManager.canEditTile(level, event.getPos()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.RightClickBlock event) -> {
      var player = event.getPlayer();
      var hit = event.getHitVec();
      if (player instanceof ServerPlayer owner && owner.getCommandSenderWorld() instanceof ServerLevel level) {
        if (ZoneTicketManager.rejectBlockUse(owner, hit)) event.setCanceled(true);
        else if (ZoneTicketManager.hasZone(level) && ZoneTicketManager.rejectPlacement(owner, event.getHand(), hit,
                pos -> ZoneTicketManager.ownsPosition(level, pos))) event.setUseItem(net.minecraftforge.eventbus.api.Event.Result.DENY);
      } else if (player.getCommandSenderWorld().isClientSide && ZoneCursorTarget.rejectPlacement(player, event.getHand(), hit)) {
        event.setUseItem(net.minecraftforge.eventbus.api.Event.Result.DENY);
      }
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.world.BlockEvent.BreakEvent event) -> {
      if (event.getWorld() instanceof ServerLevel level && (!ZoneObserverSession.permitsSimulation(event.getPlayer()) && !(event.getPlayer() instanceof ServerPlayer proxy && ZoneCrossInteraction.action(proxy, event.getPos()))
          || !ZoneTicketManager.canEditTile(level, event.getPos()))) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.HIGHEST,
        (net.minecraftforge.event.entity.player.PlayerInteractEvent event) -> {
      if (event.isCancelable() && event.getPlayer() instanceof ServerPlayer owner && !ZoneObserverSession.permitsSimulation(owner) && !ZoneCrossInteraction.action(owner))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.world.ExplosionEvent.Detonate event) -> {
      if (event.getWorld() instanceof ServerLevel level)
        ZoneTicketManager.boundaryDetonate(level, event.getExplosion(), event.getAffectedBlocks(), event.getAffectedEntities());
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.EntityItemPickupEvent event) -> {
      if (event.getPlayer() instanceof ServerPlayer owner && ZoneTicketManager.rejectPickup(owner, event.getItem()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,EnvironmentTransfer::playerDrankMilk);
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,EnvironmentTransfer::playerDied);
     MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::loaded);
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::unloaded);
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::watch);
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::unwatch);
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::playerSaved);
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::worldSaved);
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.server.ServerStoppingEvent event) -> StreamingWorld.stopping(event.getServer()));
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.server.ServerStoppedEvent event) -> StreamingWorld.stopped(event.getServer()));
  }

  void tunerScroll(net.minecraftforge.client.event.InputEvent.MouseScrollEvent event) {
    if (ZoneTunerClient.scroll(Minecraft.getInstance(), event.getScrollDelta())) event.setCanceled(true);
  }

  void boundaryInput(net.minecraftforge.client.event.InputEvent.ClickInputEvent event) {
    if (event.isUseItem() && ZoneTunerClient.eligible(Minecraft.getInstance())) {
      event.setSwingHand(false);
      event.setCanceled(true);
      return;
    }
    if (!event.isUseItem() && ZoneCursorTarget.rejectHit(Minecraft.getInstance())
        && !(event.isPickBlock() && ZoneCursorTarget.canPick(Minecraft.getInstance()))) {
      event.setSwingHand(false);
      event.setCanceled(true);
    }
  }
}
