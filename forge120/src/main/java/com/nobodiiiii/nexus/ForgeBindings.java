package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.BuildCreativeModeTabContentsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.*;

/** API differences at the Forge boundary. Gameplay and command handling live in Nexus. */
final class ForgeBindings {
  static final String VERSION = "1.20.1";

  static Entity clipActor(Entity actor) { return actor; }
  static Class<?> commandPacket() { return net.minecraft.network.protocol.game.ServerboundChatCommandPacket.class; }
  static void finishDiscard(com.mojang.blaze3d.vertex.BufferBuilder builder) {
    var skipped = builder.endOrDiscardIfEmpty();
    if (skipped != null) skipped.release();
  }

  // Resolve the loader's base HUD after registration. The foreground already renders it.
  private static final class BaseHud {
    static final java.util.List<net.minecraftforge.client.gui.overlay.NamedGuiOverlay> layers =
        java.util.Arrays.stream(net.minecraftforge.client.gui.overlay.VanillaGuiOverlay.values())
            .map(net.minecraftforge.client.gui.overlay.VanillaGuiOverlay::type).toList();
  }

  static IForgeRegistry<BlockEntityType<?>> blockEntities() {
    return ForgeRegistries.BLOCK_ENTITY_TYPES;
  }

  static boolean hasLootTable(MinecraftServer server, net.minecraft.resources.ResourceLocation id) {
    return server.getLootData().getKeys(net.minecraft.world.level.storage.loot.LootDataType.TABLE).contains(id);
  }
  static net.minecraft.core.particles.ParticleOptions particle(com.mojang.brigadier.StringReader reader)
      throws com.mojang.brigadier.exceptions.CommandSyntaxException {
    return net.minecraft.commands.arguments.ParticleArgument.readParticle(reader,
        net.minecraft.core.registries.BuiltInRegistries.PARTICLE_TYPE.asLookup());
  }
  static BakedModel transform(com.mojang.blaze3d.vertex.PoseStack pose, BakedModel model, ItemDisplayContext context) {
    return net.minecraftforge.client.ForgeHooksClient.handleCameraTransforms(pose, model, context, false);
  }
  static double blockReach(net.minecraft.world.entity.player.Player player) {
        return player.getBlockReach();
  }
  static double entityReach(net.minecraft.world.entity.player.Player player) {
        return player.getEntityReach();
  }
  static void rebuild(ChunkRenderDispatcher dispatcher, ChunkRenderDispatcher.RenderChunk chunk,
                      net.minecraft.client.renderer.chunk.RenderRegionCache regions) {
    chunk.rebuildChunkAsync(dispatcher, regions);
  }

  static Item.Properties tuner(boolean enabled) {
    // Forge 1.20 adds the enabled tuners in BuildCreativeModeTabContentsEvent.
    return new Item.Properties().stacksTo(1);
  }
  static Item unavailableBlock() {
    return new AppearanceClient.UnknownItem();
  }
  static BlockBehaviour.Properties blockProperties() {
    return BlockBehaviour.Properties.of();
  }
  static ServerLevel level(ServerPlayer player) { return player.serverLevel(); }
  static ServerLevel dimension(MinecraftServer server, String id) {
    return server.getLevel(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
        new net.minecraft.resources.ResourceLocation(id)));
  }
  static MinecraftServer server(TickEvent.ServerTickEvent event) {
    return event.getServer();
  }
  static Component text(String value) {
    return Component.literal(value);
  }
  static void open(Minecraft mc, String name) {
    mc.setScreen(new GenericDirtMessageScreen(net.minecraft.network.chat.Component.translatable("selectWorld.data_read")));
    mc.createWorldOpenFlows().loadLevel(new TitleScreen(), name);
  }
  static void ready(MinecraftServer server) {
  }

  /** Transparent input barrier; world rendering and chunk delivery continue behind it. */
  static final class FreezeScreen extends net.minecraft.client.gui.screens.Screen {
    FreezeScreen() {
      super(Component.literal("Epoch Nexus handoff"));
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
        net.minecraft.client.gui.GuiGraphics graphics, int x, int y, float partial) {}
  }

  static void spaceLoaded(net.minecraft.world.level.chunk.LevelChunk chunk) {
    MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.level.ChunkEvent.Load(chunk,false));
  }
  static void spaceUnloaded(net.minecraft.world.level.chunk.LevelChunk chunk) {
    MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.level.ChunkEvent.Unload(chunk));
  }
  static org.joml.Quaternionf spaceRotation(float x, float y, float z, float w) {
    return new org.joml.Quaternionf(x, y, z, w);
  }
  static net.minecraft.util.RandomSource spaceRandom() { return net.minecraft.util.RandomSource.create(); }
  static net.minecraft.world.phys.Vec3 particlePosition(net.minecraft.client.particle.Particle particle) {
    return particle.getPos();
  }

  ForgeBindings(Nexus entry) {
    IEventBus bus = FMLJavaModLoadingContext.get().getModEventBus();
    // Keep registry identities for existing saves even with the session engine disabled.
    Nexus.BLOCKS.register(bus);
    Nexus.ITEMS.register(bus);
    Nexus.ENTITIES.register(bus);
    if (!Features.SESSION) return;
    if (Features.MODELS) bus.addListener(AppearanceClient::itemModels);
    MinecraftForge.EVENT_BUS.register(ClientAudio.class);
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.ScreenEvent.Opening e)->{
      Object screen=e.getNewScreen();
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
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderHandEvent e)->{
      if (WorldAccess.zoneObserver()) {
        e.setCanceled(true);
        return;
      }
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderGuiEvent.Pre e)->{
      if (!WorldAccess.zoneObserver() || ZoneFramePresenter.capturingUseHud()) return;
      if (!(Minecraft.getInstance().gui instanceof net.minecraftforge.client.gui.overlay.ForgeGui gui)) {
        ZoneRenderSession.diagnostic("zoneHotbarError", "Native ForgeGui.renderHotbar is unavailable");
        return;
      }
      ZoneFramePresenter.captureHotbar(() -> {
        gui.setupOverlayRenderState(true, false);
        gui.renderHotbar(e.getPartialTick(), e.getGuiGraphics());
        e.getGuiGraphics().flush();
      });
      e.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderGuiOverlayEvent.Pre e)->{
      if (ZoneFramePresenter.capturingUseHud()) {
        if (BaseHud.layers.contains(e.getOverlay())) e.setCanceled(true);
        return;
      }
      if (e.getOverlay() == net.minecraftforge.client.gui.overlay.VanillaGuiOverlay.HOTBAR.type()
          && ZoneFramePresenter.paintHotbar()) e.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST, (net.minecraftforge.client.event.ScreenEvent.Opening e) -> {
      if (e.getNewScreen() != null) ZoneNativeInput.clearHeld();
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.living.LivingEvent.LivingTickEvent e) -> {
      if (e.getEntity() instanceof net.minecraft.client.player.LocalPlayer && ZoneNativeInput.holdLocalTick()) e.setCanceled(true);
    });
    HandoffFence.register();
    NexusScreen.registerKey(bus);
    bus.addListener((net.minecraftforge.client.event.RegisterShadersEvent event) -> ZoneRenderCapture.reload());
    if (Features.AREA_TUNER || Features.CHUNK_TUNER) bus.addListener(this::creativeTabContents);
    MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent e) -> entry.serverTick(server(e), e.phase == TickEvent.Phase.START));
    MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent e) -> entry.clientTick(e.phase == TickEvent.Phase.START));
    MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> entry.renderTick(e.phase == TickEvent.Phase.START));
    ZoneNativeCamera.register();
    if (Features.SPACE) {
      MinecraftForge.EVENT_BUS.addListener(SpaceTracking::tick);
      MinecraftForge.EVENT_BUS.addListener(SpaceTracking::stopped);
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderLevelStageEvent event) -> {
        if (event.getStage()==net.minecraftforge.client.event.RenderLevelStageEvent.Stage.AFTER_ENTITIES)
          SpaceClient.render(event.getPoseStack(),event.getPartialTick(),event.getCamera(),event.getFrustum());
      });
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.level.LevelEvent.Unload event) -> SpaceClient.close(event.getLevel()));
      ZoneParticleDraw.transform=SpaceClient::particle;
    }
    MinecraftForge.EVENT_BUS.addListener(ZoneBorder::render);
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.RenderLevelStageEvent event) -> {
      if (AppearanceClient.flushTwitchAt(event.getStage())) AppearanceClient.flushAlpha(event.getPoseStack());
    });
    if (Features.OUTLINE)
      MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.client.event.RenderHighlightEvent.Block event) -> {
          if (ZoneRenderCapture.deferProxyOutline(event.getTarget(), event.getCamera())) event.setCanceled(true);
        });
    MinecraftForge.EVENT_BUS.addListener(this::boundaryInput);
    if (Features.AREA_TUNER) MinecraftForge.EVENT_BUS.addListener(this::tunerScroll);
    if (Features.COMMANDS)
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.RegisterCommandsEvent event) -> ZoneCommands.register(event.getDispatcher()));
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) -> {
      if (event.getEntity() instanceof ServerPlayer player) StreamingWorld.joinZonePlayer(player.serverLevel(), player);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.entity.living.MobSpawnEvent.PositionCheck event) -> {
          if (!ZoneTicketManager.canSpawn(event.getLevel(), event.getX(), event.getY(), event.getZ()))
            event.setResult(net.minecraftforge.eventbus.api.Event.Result.DENY);
        });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.entity.EntityJoinLevelEvent event) -> {
          if (!ZoneTicketManager.canJoin(event.getLevel(), event.getEntity(), event.loadedFromDisk())) event.setCanceled(true);
        });
    MinecraftForge.EVENT_BUS.addListener(ForgeWorldAdapter::worldOpened);
    if (Features.HANDOFF_MANUAL || Features.LEGACY_INVENTORY) {
      MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.ScreenEvent.Init.Post event) ->
        ZoneInventorySwitch.attach(event.getScreen(), event::addListener));
      MinecraftForge.EVENT_BUS.addListener(InventoryTabButton::positionEffects);
      MinecraftForge.EVENT_BUS.addListener(InventoryTabButton::handleTabRelease);
    }
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.level.PistonEvent.Pre event) -> {
      if (ZoneStructureFence.rejectPiston(event.getLevel(), event.getPos(), event.getDirection(),
              event.getPistonMoveType().isExtend, event::getStructureHelper)) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.level.BlockEvent.EntityPlaceEvent event) -> {
      var changes = event instanceof net.minecraftforge.event.level.BlockEvent.EntityMultiPlaceEvent multiple
          ? multiple.getReplacedBlockSnapshots() : java.util.List.of(event.getBlockSnapshot());
      if (ZoneStructureFence.rejectPlacement(event.getLevel(), changes)) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.living.LivingAttackEvent event) -> {
      if (!ZoneObserverSession.permitsSimulation(event.getEntity())
          || !ZoneTicketManager.acceptsAttack(event.getSource().getDirectEntity(), event.getEntity())) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.living.LivingChangeTargetEvent event) -> {
      if (!ZoneObserverSession.permitsSimulation(event.getNewTarget())) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.AttackEntityEvent event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.EntityInteract event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.EntityInteractSpecific event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.LeftClickBlock event) -> {
      if (event.getLevel() instanceof ServerLevel level && !ZoneTicketManager.canEditTile(level, event.getPos()))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerInteractEvent.RightClickBlock event) -> {
      var player = event.getEntity();
      var hit = event.getHitVec();
      if (player instanceof ServerPlayer owner && owner.getCommandSenderWorld() instanceof ServerLevel level) {
        if (ZoneTicketManager.rejectBlockUse(owner, hit)) event.setCanceled(true);
        else if (ZoneTicketManager.hasZone(level) && ZoneTicketManager.rejectPlacement(owner, event.getHand(), hit,
                pos -> ZoneTicketManager.ownsPosition(level, pos))) event.setUseItem(net.minecraftforge.eventbus.api.Event.Result.DENY);
      } else if (player.getCommandSenderWorld().isClientSide && ZoneCursorTarget.rejectPlacement(player, event.getHand(), hit)) {
        event.setUseItem(net.minecraftforge.eventbus.api.Event.Result.DENY);
      }
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.level.BlockEvent.BreakEvent event) -> {
      if (event.getLevel() instanceof ServerLevel level && (!ZoneObserverSession.permitsSimulation(event.getPlayer()) && !(event.getPlayer() instanceof ServerPlayer proxy && ZoneCrossInteraction.action(proxy, event.getPos()))
          || !ZoneTicketManager.canEditTile(level, event.getPos()))) event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.HIGHEST,
        (net.minecraftforge.event.entity.player.PlayerInteractEvent event) -> {
      if (event.isCancelable() && event.getEntity() instanceof ServerPlayer owner && !ZoneObserverSession.permitsSimulation(owner) && !ZoneCrossInteraction.action(owner))
        event.setCanceled(true);
    });
    MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.LOWEST,
        (net.minecraftforge.event.level.ExplosionEvent.Detonate event) -> {
      if (event.getLevel() instanceof ServerLevel level)
        ZoneTicketManager.boundaryDetonate(level, event.getExplosion(), event.getAffectedBlocks(), event.getAffectedEntities());
    });
    MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.EntityItemPickupEvent event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectPickup(owner, event.getItem()))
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

  void creativeTabContents(BuildCreativeModeTabContentsEvent event) {
    if (event.getTabKey().equals(CreativeModeTabs.TOOLS_AND_UTILITIES)) {
      if (Features.AREA_TUNER) event.accept(Nexus.ZONE_TUNER);
      if (Features.CHUNK_TUNER) event.accept(Nexus.CHUNK_TUNER);
    }
  }

  void tunerScroll(net.minecraftforge.client.event.InputEvent.MouseScrollingEvent event) {
    if (ZoneTunerClient.scroll(Minecraft.getInstance(), event.getScrollDelta())) event.setCanceled(true);
  }

  void boundaryInput(net.minecraftforge.client.event.InputEvent.InteractionKeyMappingTriggered event) {
    if (event.isUseItem() && ZoneTunerClient.eligible(Minecraft.getInstance())) {
      event.setSwingHand(false);
      event.setCanceled(true);
      return;
    }
    // Use is routed after this event so other listeners can cancel before dispatch.
    if (!event.isUseItem() && ZoneCursorTarget.rejectHit(Minecraft.getInstance())
        && !(event.isPickBlock() && ZoneCursorTarget.canPick(Minecraft.getInstance()))) {
      event.setSwingHand(false);
      event.setCanceled(true);
    }
  }
}
