package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.*;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.registries.*;

/** API differences at the NeoForge boundary. Gameplay and command handling live in Nexus. */
final class ForgeBindings {
  static final String VERSION = "1.21.1";

  static CollisionContext clipActor(Entity actor) {
    return actor==null ? CollisionContext.empty() : CollisionContext.of(actor);
  }

  // NeoForge exposes the native HUD as public constants, not an enum.
  private static final class BaseHud {
    static final java.util.Set<net.minecraft.resources.ResourceLocation> layers = new java.util.HashSet<>();
    static {
      try {
        for (var field : net.neoforged.neoforge.client.gui.VanillaGuiLayers.class.getFields())
          if (field.getType() == net.minecraft.resources.ResourceLocation.class && java.lang.reflect.Modifier.isStatic(field.getModifiers()))
            layers.add((net.minecraft.resources.ResourceLocation)field.get(null));
      } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot bind native HUD layers",failure); }
    }
  }

  static boolean hasLootTable(MinecraftServer server, net.minecraft.resources.ResourceLocation id) {
    return server.reloadableRegistries().getKeys(net.minecraft.core.registries.Registries.LOOT_TABLE).contains(id);
  }
  static net.minecraft.core.particles.ParticleOptions particle(com.mojang.brigadier.StringReader reader)
      throws com.mojang.brigadier.exceptions.CommandSyntaxException {
    return net.minecraft.commands.arguments.ParticleArgument.readParticle(reader,
        ModernPlatform.registries());
  }
  static BakedModel transform(com.mojang.blaze3d.vertex.PoseStack pose, BakedModel model, ItemDisplayContext context) {
    return net.neoforged.neoforge.client.ClientHooks.handleCameraTransforms(pose, model, context, false);
  }
  static double blockReach(net.minecraft.world.entity.player.Player player) {
    return player.blockInteractionRange();
  }
  static double entityReach(net.minecraft.world.entity.player.Player player) {
    return player.entityInteractionRange();
  }
  static void rebuild(SectionRenderDispatcher dispatcher, SectionRenderDispatcher.RenderSection chunk,
                      net.minecraft.client.renderer.chunk.RenderRegionCache regions) {
    chunk.rebuildSectionAsync(dispatcher, regions);
  }

  static Item.Properties tuner() {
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
        net.minecraft.resources.ResourceLocation.parse(id)));
  }
  static Component text(String value) {
    return Component.literal(value);
  }
  static void open(Minecraft mc, String name) {
    mc.setScreen(new GenericMessageScreen(net.minecraft.network.chat.Component.translatable("selectWorld.data_read")));
    mc.createWorldOpenFlows().openWorld(name, () -> mc.setScreen(new TitleScreen()));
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

  ForgeBindings(Nexus entry, IEventBus bus) {
    // Keep registry identities for existing saves even with the session engine disabled.
    Nexus.BLOCKS.register(bus);
    Nexus.ITEMS.register(bus);
    Nexus.ENTITIES.register(bus);
    if (!Features.SESSION) return;
    if (Features.MODELS) bus.addListener(AppearanceClient::itemModels);
    NeoForge.EVENT_BUS.register(ClientAudio.class);
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ScreenEvent.Opening e)->{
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
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderHandEvent e)->{
      if (WorldAccess.zoneObserver()) {
        e.setCanceled(true);
        return;
      }
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderGuiLayerEvent.Pre e) -> {
      boolean hotbar = e.getName().equals(net.neoforged.neoforge.client.gui.VanillaGuiLayers.HOTBAR);
      if (WorldAccess.zoneObserver()) {
        if (ZoneFramePresenter.capturingUseHud() && !BaseHud.layers.contains(e.getName())) return;
        if (hotbar) ZoneFramePresenter.captureHotbar(() -> {
          e.getLayer().render(e.getGuiGraphics(), e.getPartialTick());
          e.getGuiGraphics().flush();
        });
        e.setCanceled(true);
      } else if (hotbar && ZoneFramePresenter.paintHotbar()) e.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST, (net.neoforged.neoforge.client.event.ScreenEvent.Opening e) -> {
      if (e.getNewScreen() != null) ZoneNativeInput.clearHeld();
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.tick.EntityTickEvent.Pre e) -> {
      if (e.getEntity() instanceof net.minecraft.client.player.LocalPlayer && ZoneNativeInput.holdLocalTick()) e.setCanceled(true);
    });
    bus.addListener(HandoffFence::register);
    bus.addListener(net.neoforged.bus.api.EventPriority.LOWEST, com.nobodiiiii.nexus.box.ZoneProxyBlockEntity::register);
    NexusScreen.registerKey(bus);
    bus.addListener((net.neoforged.neoforge.client.event.RegisterShadersEvent event) -> ZoneRenderCapture.reload());
    if (Features.AREA_TUNER || Features.CHUNK_TUNER) bus.addListener(this::creativeTabContents);
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.tick.ServerTickEvent.Pre e) -> entry.serverTick(e.getServer(), true));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.tick.ServerTickEvent.Post e) -> entry.serverTick(e.getServer(), false));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Pre e) -> entry.clientTick(true));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e) -> entry.clientTick(false));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderFrameEvent.Pre e) -> entry.renderTick(true));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderFrameEvent.Post e) -> entry.renderTick(false));
    NeoForge.EVENT_BUS.addListener(ZoneBorder::render);
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderLevelStageEvent event) -> {
      if (AppearanceClient.flushTwitchAt(event.getStage())) AppearanceClient.flushAlpha(event.getPoseStack());
    });
    if (Features.OUTLINE)
      NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
        (net.neoforged.neoforge.client.event.RenderHighlightEvent.Block event) -> {
          if (ZoneRenderCapture.deferProxyOutline(event.getTarget(), event.getCamera())) event.setCanceled(true);
        });
    NeoForge.EVENT_BUS.addListener(this::boundaryInput);
    if (Features.AREA_TUNER) NeoForge.EVENT_BUS.addListener(this::tunerScroll);
    if (Features.COMMANDS)
      NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.RegisterCommandsEvent e) -> ZoneCommands.register(e.getDispatcher()));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) -> {
      if (event.getEntity() instanceof ServerPlayer player) StreamingWorld.joinZonePlayer(player.serverLevel(), player);
    });
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
        (net.neoforged.neoforge.event.entity.living.MobSpawnEvent.PositionCheck event) -> {
          if (!ZoneTicketManager.canSpawn(event.getLevel(), event.getX(), event.getY(), event.getZ()))
            event.setResult(net.neoforged.neoforge.event.entity.living.MobSpawnEvent.PositionCheck.Result.FAIL);
        });
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
        (net.neoforged.neoforge.event.entity.EntityJoinLevelEvent event) -> {
          if (!ZoneTicketManager.canJoin(event.getLevel(), event.getEntity(), event.loadedFromDisk())) event.setCanceled(true);
        });
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::worldOpened);
    if (Features.HANDOFF_MANUAL || Features.LEGACY_INVENTORY) {
      NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ScreenEvent.Init.Post event) ->
        ZoneInventorySwitch.attach(event.getScreen(), event::addListener));
      NeoForge.EVENT_BUS.addListener(InventoryTabButton::positionEffects);
      NeoForge.EVENT_BUS.addListener(InventoryTabButton::handleTabRelease);
    }
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.PistonEvent.Pre event) -> {
      if (ZoneStructureFence.rejectPiston(event.getLevel(), event.getPos(), event.getDirection(),
              event.getPistonMoveType().isExtend, event::getStructureHelper)) event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent event) -> {
      var changes = event instanceof net.neoforged.neoforge.event.level.BlockEvent.EntityMultiPlaceEvent multiple
          ? multiple.getReplacedBlockSnapshots() : java.util.List.of(event.getBlockSnapshot());
      if (ZoneStructureFence.rejectPlacement(event.getLevel(), changes)) event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent event) -> {
      if (!ZoneObserverSession.permitsSimulation(event.getEntity())
          || !ZoneTicketManager.acceptsAttack(event.getSource().getDirectEntity(), event.getEntity())) event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.living.LivingChangeTargetEvent event) -> {
      if (!ZoneObserverSession.permitsSimulation(event.getNewAboutToBeSetTarget())) event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.AttackEntityEvent event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.EntityInteract event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.EntityInteractSpecific event) -> {
      if (event.getEntity() instanceof ServerPlayer owner && ZoneTicketManager.rejectEntityInteraction(owner, event.getTarget()))
        event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.LeftClickBlock event) -> {
      if (event.getLevel() instanceof ServerLevel level && !ZoneTicketManager.canEditTile(level, event.getPos()))
        event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.RightClickBlock event) -> {
      var player = event.getEntity();
      var hit = event.getHitVec();
      if (player instanceof ServerPlayer owner && owner.getCommandSenderWorld() instanceof ServerLevel level) {
        if (ZoneTicketManager.rejectBlockUse(owner, hit)) event.setCanceled(true);
        else if (ZoneTicketManager.hasZone(level) && ZoneTicketManager.rejectPlacement(owner, event.getHand(), hit,
                pos -> ZoneTicketManager.ownsPosition(level, pos))) event.setUseItem(net.neoforged.neoforge.common.util.TriState.FALSE);
      } else if (player.getCommandSenderWorld().isClientSide && ZoneCursorTarget.rejectPlacement(player, event.getHand(), hit)) {
        event.setUseItem(net.neoforged.neoforge.common.util.TriState.FALSE);
      }
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.BreakEvent event) -> {
      if (event.getLevel() instanceof ServerLevel level && (!ZoneObserverSession.permitsSimulation(event.getPlayer()) && !(event.getPlayer() instanceof ServerPlayer proxy && ZoneCrossInteraction.action(proxy, event.getPos()))
          || !ZoneTicketManager.canEditTile(level, event.getPos()))) event.setCanceled(true);
    });
    NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerInteractEvent.RightClickBlock e) -> fenceInteraction(e));
    NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerInteractEvent.RightClickItem e) -> fenceInteraction(e));
    NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerInteractEvent.LeftClickBlock e) -> fenceInteraction(e));
    NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerInteractEvent.EntityInteract e) -> fenceInteraction(e));
    NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, (PlayerInteractEvent.EntityInteractSpecific e) -> fenceInteraction(e));
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
        (net.neoforged.neoforge.event.level.ExplosionEvent.Detonate event) -> {
      if (event.getLevel() instanceof ServerLevel level)
        ZoneTicketManager.boundaryDetonate(level, event.getExplosion(), event.getAffectedBlocks(), event.getAffectedEntities());
    });
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent.Pre event) -> {
      if (event.getPlayer() instanceof ServerPlayer owner && ZoneTicketManager.rejectPickup(owner, event.getItemEntity()))
        event.setCanPickup(net.neoforged.neoforge.common.util.TriState.FALSE);
    });
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,EnvironmentTransfer::playerDrankMilk);
    NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,EnvironmentTransfer::playerDied);
     NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::loaded);
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::unloaded);
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::watch);
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::unwatch);
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::playerSaved);
    NeoForge.EVENT_BUS.addListener(ForgeWorldAdapter::worldSaved);
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.server.ServerStoppingEvent event) -> StreamingWorld.stopping(event.getServer()));
    NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.server.ServerStoppedEvent event) -> StreamingWorld.stopped(event.getServer()));
  }

  private static <E extends PlayerInteractEvent & net.neoforged.bus.api.ICancellableEvent> void fenceInteraction(E event) {
    if (event.getEntity() instanceof ServerPlayer owner && !ZoneObserverSession.permitsSimulation(owner)
        && !ZoneCrossInteraction.action(owner)) event.setCanceled(true);
  }

  void creativeTabContents(BuildCreativeModeTabContentsEvent event) {
    if (event.getTabKey().equals(CreativeModeTabs.TOOLS_AND_UTILITIES)) {
      if (Features.AREA_TUNER) event.accept(Nexus.ZONE_TUNER.get());
      if (Features.CHUNK_TUNER) event.accept(Nexus.CHUNK_TUNER.get());
    }
  }

  void tunerScroll(net.neoforged.neoforge.client.event.InputEvent.MouseScrollingEvent event) {
    if (ZoneTunerClient.scroll(Minecraft.getInstance(), event.getScrollDeltaY())) event.setCanceled(true);
  }

  void boundaryInput(net.neoforged.neoforge.client.event.InputEvent.InteractionKeyMappingTriggered event) {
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
