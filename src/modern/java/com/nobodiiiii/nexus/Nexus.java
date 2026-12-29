package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import com.nobodiiiii.nexus.ForgeBindings.FreezeScreen;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;

public class Nexus extends ModernRegistry {
  private static final PauseOverride focusPause = new PauseOverride();
  public static final String VERSION = ForgeBindings.VERSION;
  static Nexus instance;
  private static volatile BridgeFiles files;
  private volatile boolean frozen, announced;
  private boolean zoneSourceFenced;
  private volatile int renderTicks;
  private long heartbeatAt;
  private volatile long grabAfter;
  private boolean focusPending;
  private volatile double[] heldPose;
  private Boolean previousNoGravity;
  private volatile boolean clientJoined;
  static boolean audioHeld() {
    Nexus epoch = instance;
    return epoch != null && (epoch.frozen || epoch.heldPose != null);
  }

  void holdClient(double[] pose) {
    holdClient(pose, false);
  }

  private void holdClient(double[] pose, boolean zoneCrossing) {
    Minecraft mc = Minecraft.getInstance();
    heldPose = pose.clone();
    if (mc.player != null && previousNoGravity == null) previousNoGravity = mc.player.isNoGravity();
    grabAfter = 0;
    net.minecraft.client.KeyMapping.releaseAll();
    if (!zoneCrossing && (mc.screen == null || !mc.screen.isPauseScreen())) {
    mc.mouseHandler.releaseMouse();
    if (!(mc.screen instanceof FreezeScreen)) mc.setScreen(new FreezeScreen());
    }
    enforceClientPose();
  }

  void enforceClientPose() {
    double[] pose = heldPose;
    Minecraft mc = Minecraft.getInstance();
    if (pose == null || mc.player == null) return;
    net.minecraft.client.KeyMapping.releaseAll();
    mc.player.input.forwardImpulse = mc.player.input.leftImpulse = 0;
    mc.player.input.jumping = mc.player.input.shiftKeyDown = false;
    mc.player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
    mc.player.setNoGravity(true);
    mc.player.setPos(pose[0], pose[1], pose[2]);
    mc.player.xo = mc.player.xOld = pose[0];
    mc.player.yo = mc.player.yOld = pose[1];
    mc.player.zo = mc.player.zOld = pose[2];
    mc.player.setYRot((float) pose[3]);
    mc.player.yRotO = (float) pose[3];
    mc.player.setXRot((float) pose[4]);
    mc.player.xRotO = (float) pose[4];
  }

  void requestClientHold(double[] pose) throws Exception {
    requestClientHold(pose, false);
  }

  void requestClientHold(double[] pose, boolean applySettings) throws Exception {
    requestClientHold(pose, applySettings, false);
  }

  private void requestClientHold(double[] pose, boolean applySettings, boolean zoneCrossing) throws Exception {
    java.util.concurrent.CompletableFuture<Void> applied =
        new java.util.concurrent.CompletableFuture<>();
    Minecraft.getInstance()
        .execute(
            () -> {
              try {
                Minecraft client=Minecraft.getInstance();
                if (pose==null && client.player==null) throw new IllegalStateException("Cannot hold an absent client player");
                holdClient(pose!=null?pose:new double[]{client.player.getX(),client.player.getY(),client.player.getZ(),
                        client.player.getYRot(),client.player.getXRot()}, zoneCrossing);
                if (pose == null) ClientSettingsSync.captureNow(client);
                if (applySettings && !AutoRuntime.managed()) ClientSettingsSync.applyFromSession(client, focusPause);
                applied.complete(null);
              } catch (Exception error) {
                applied.completeExceptionally(error);
              }
            });
    applied.get(10, java.util.concurrent.TimeUnit.SECONDS);
  }

  void resetWorld() {
    ZoneNativeInput.reset();
    ZoneBorderState.clear();
    zoneSourceFenced = frozen = announced = clientJoined = false;
    Minecraft.getInstance().execute(() -> {
      Minecraft mc = Minecraft.getInstance();
      ZoneTunerClient.reset();
      ZoneNativeInput.clearHeld();
      mc.options.pauseOnLostFocus = focusPause.update(mc.options.pauseOnLostFocus, false);
      heldPose = null;  grabAfter = 0; previousNoGravity = null; renderTicks = 0;
    });
  }

  // A diagnostic read must never acquire a profile or create a control channel.
  static BridgeFiles bridge() { return files; }

  public Nexus() {
    java.util.function.Supplier<Path> archive = () -> ModernPlatform.archive();
    ProjectionCache.archive(Nexus.class, archive);
    try {
      var game = ModernPlatform.game();
      var lock = InstanceLock.acquire(game, VERSION);
      // The mount is negotiated before the guest can present its first frame.
      var nativeCode=com.nobodiiiii.nexus.gpu.GpuBridgeLoader.load(game,true);
      if (!nativeCode.available()) com.nobodiiiii.nexus.bridge.NexusLog.WARNING.log(
          "地形共享内存不可用，将保留原生逐列核验 " + nativeCode.detail());
      AutoRuntime.initialize(game, VERSION, lock);
      InventoryTabIcon.prepare(game);
      com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.initialize(Nexus.class);
      Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        try { lock.close(); } catch (java.io.IOException ignored) {}
      }, "Epoch Nexus instance lock"));
    } catch (java.io.IOException occupied) {
      throw new java.io.UncheckedIOException(occupied);
    }
    files = new BridgeFiles(AutoRuntime.controlDirectory(), VERSION);
    instance = this;
    ZoneLocalSession.install(ModernSessionPlatform.INSTANCE);
    ZoneRenderSession.install(ModernRenderPlatform.INSTANCE);
  }

  void renderTick(boolean start) {
    if (start && Features.BORDERLESS) BorderlessWindow.finishStyle();
    if (start && Features.ITEM_APPEARANCE) ModernItemIcons.frame();
    var server = Minecraft.getInstance().getSingleplayerServer();
    if (!AutoRuntime.managed() && (server == null || server.isPublished())) return;
    if (start) AppearanceClient.tick();
    if (start) {
      enforceClientPose();
      return;
    }
    Minecraft mc = Minecraft.getInstance();
    restoreInputFocus(mc);
    ZoneNativeInput.checkHeldContext(mc, frozen || heldPose != null);
    ZoneCrossInteraction.hint(mc);
    bridge().windowHandle = mc.getWindow().getWindow();
    synchronized (bridge()) {
      boolean ready =
        mc.level != null
            && mc.player != null
            && (mc.screen == null || mc.screen instanceof FreezeScreen)
            && ++renderTicks > 20
            && ModernPlatform.rendered(mc);
      bridge().presented(ready);
    }
  }

  void clientTick(boolean start) {
    if (!start) ZoneCameraClient.restoreEye();
    if (start) {
      Minecraft mc = Minecraft.getInstance();
      ZoneInputRouter.pump(mc);
      ClientAudio.update(mc);
    }
    if (!start) {
      ZoneLocalSession.tick();
      ZoneEntryScreen.showIfWaiting(Minecraft.getInstance());
      ZoneMapSurface.serve();
      if (Features.AREA_TUNER || Features.CHUNK_TUNER) ZoneTunerClient.tick(Minecraft.getInstance());
      if (Features.HOTKEY) NexusScreen.checkKey();
    }

    var integrated = Minecraft.getInstance().getSingleplayerServer();
    if (!AutoRuntime.managed() && (integrated == null || integrated.isPublished())) {
      // The title screen is also the discovery endpoint. Keep the local status
      // current there without opening a session or reporting a world as ready.
      var client = Minecraft.getInstance();
      if (!start && integrated == null && client.level == null && client.screen instanceof TitleScreen
          && client.getOverlay() == null && System.currentTimeMillis() - heartbeatAt >= 2000) {
        heartbeatAt = System.currentTimeMillis();
        bridge().diagnostics.put("clientScreen", client.screen.getClass().getName());
        bridge().heartbeat();
      }
      return;
    }
    enforceClientPose();
    Minecraft mc = Minecraft.getInstance();
    if (!frozen && heldPose==null) ZoneCameraClient.observe(mc,start);
    if (start)
      ZoneNativeInput.update(mc, frozen || heldPose != null);
    if (start) return;
    clientJoined = mc.level!=null && mc.player!=null;
    HandoffFence.sendZoneMotion(ZoneNativeInput.sample(mc, frozen || heldPose != null));

    mc.options.pauseOnLostFocus = focusPause.update(mc.options.pauseOnLostFocus,
        ZoneEntry.waiting() || frozen || WorldAccess.zoneProjection() != null || WorldAccess.zonePlayerAttached()
            || (AutoRuntime.managed() && !announced) || bridge().needsWorldTick());
    if (System.currentTimeMillis() - heartbeatAt > 250) {
      heartbeatAt = System.currentTimeMillis();

      bridge().diagnostics.put("clientScreen", mc.screen == null ? "" : mc.screen.getClass().getName());
      if (mc.level != null && !frozen && heldPose == null && !WorldAccess.zoneObserver()) ClientSettingsSync.publishIfChanged(mc);
      if (AutoRuntime.managed()) bridge().diagnostics.put("storedItems", new java.util.ArrayList<>(ZoneUiRuntime.stored(mc)));
      bridge().heartbeat();
      bridge().diagnostics.put("clientFrozen", heldPose != null);
      if (mc.player != null) {
        bridge()
            .diagnostics
            .put(
                "clientCamera",
                Arrays.asList(
                    mc.player.getX(),
                    mc.player.getY(),
                    mc.player.getZ(),
                    mc.player.getYRot(),
                    mc.player.getXRot()));
        bridge().diagnostics.put("clientSelectedSlot", mc.player.getInventory().selected);
      }
    }
    if (grabAfter > 0 && System.currentTimeMillis() > grabAfter) {
      releaseInput(mc);
    }
    boolean loading = ModernPlatform.loading(mc) || mc.screen instanceof LevelLoadingScreen
        || mc.screen instanceof ReceivingLevelScreen;
    WorldAccess.client(bridge(),mc.screen instanceof TitleScreen, loading,
        mc.level!=null || (mc.getSingleplayerServer()!=null && mc.getSingleplayerServer().isRunning()),
        name -> {
          ZoneObserverSession.checkObserverSpawn();
          ForgeBindings.open(mc, name);
        },
        Nexus::leaveWorld, mc::stop, () -> {
          if (!(mc.screen instanceof TitleScreen)) mc.setScreen(new TitleScreen());

        });
  }

  static void leaveWorld() {
    Minecraft mc = Minecraft.getInstance();
    // IntegratedServer.halt(false) still calls executeBlocking. The disconnect can stop
    // its task loop first, so never wait for that task on the client thread.
    var server = mc.getSingleplayerServer();
    if (mc.level != null) mc.level.disconnect();
    if (server != null && server.isRunning()) server.execute(() -> {
      if (server.isRunning()) server.halt(false);
    });
    ModernPlatform.disconnect(mc);
    mc.setScreen(new TitleScreen());
  }

  private void releaseInput(Minecraft mc) {
    releaseInput(mc, false);
  }

  private void releaseInput(Minecraft mc, boolean zone) {

    grabAfter=0;heldPose=null;
    if(mc.player!=null && previousNoGravity!=null) mc.player.setNoGravity(previousNoGravity);
    previousNoGravity=null;
    if (zone || mc.screen != null && mc.screen.isPauseScreen()) {
      focusPending = false;
      if (mc.screen instanceof FreezeScreen) mc.setScreen(null);
      return;
    }
    net.minecraft.client.KeyMapping.releaseAll();
    mc.setScreen(null);
    focusPending=true;
    restoreInputFocus(mc);
  }

  private void restoreInputFocus(Minecraft mc) {
    if (!focusPending) return;
    if (WorldAccess.zoneObserver()) { focusPending = false; return; }
    if (mc.player==null || mc.screen!=null || heldPose!=null) { focusPending=false; return; }
    if (!mc.isWindowActive()) return;
    focusPending=false;
    mc.mouseHandler.grabMouse();
    net.minecraft.client.KeyMapping.setAll();
  }

  void serverTick(MinecraftServer server, boolean start) {
    if (server == null) return;
    if (server.isDedicatedServer()) return;
    if (server instanceof net.minecraft.client.server.IntegratedServer integrated && integrated.isPublished()) {
      ZoneWorld.detach(server.overworld());
      if (start) StreamingWorld.restoreDragonFight(server);
      else StreamingWorld.tickPublished(server);
      return;
    }
    if (start) {
      StreamingWorld.restoreDragonFight(server);
      return;
    }
    endServerTick(server);
  }

  void endServerTick(MinecraftServer server) {
    if (WorldAccess.closing()) return;
    try {
      ZoneServerWake.drain(server);
      ZoneObserverSession.watchCrossing(server);
      ZoneTicketManager.tickEnvironment(server);
      StreamingWorld.bindReopenedZoneClimate(server.overworld());
      if (WorldAccess.zonePlayerAttached() || WorldAccess.zoneProjection() != null)
        bridge().diagnostics.put("zoneMspt", ModernPlatform.tickTime(server));
      if (WorldAccess.zoneProjection() != null && WorldAccess.mayPublish() && !server.getPlayerList().getPlayers().isEmpty())
        bridge().diagnostics.put("zoneServerTickAt", System.currentTimeMillis());
      if (WorldAccess.zoneOpening() && clientJoined && !server.getPlayerList().getPlayers().isEmpty() && ZoneTicketManager.residentsReady(server)) {
        announced = true;
        WorldAccess.zoneReady(bridge());
      }
      if (!frozen) {
        if (!server.getPlayerList().getPlayers().isEmpty()) {
          Path recovery = StreamingWorld.restart(server.overworld());
          if (recovery != null) {
            StreamingWorld.verifyImport(server.overworld(), recovery);
            restoreRecovery(server, StreamingWorld.readSnapshot(server.overworld(), recovery));
            StreamingWorld.resume(server.overworld());
            StreamingWorld.restarted(server.overworld());
          }
        }
        StreamingWorld.tick(server.overworld());
        ModernTerrain.endTick(server.overworld());
        ZonePlayerIndex.syncIndex(server.overworld());
      }
      if (!announced && WorldAccess.zoneProjection() == null && !server.getPlayerList().getPlayers().isEmpty()) {
        announced = true;
        ZoneTicketManager.inspectFences();
        bridge().status("", "READY", "Integrated world ready");
        ForgeBindings.ready(server);
      }
    } catch (Exception ex) {
      serverLoopFailure(ex);
      return;
    }
    pollCommands(server);
  }

  void pollCommands(MinecraftServer server) {
    try {
      do {
        BridgeFiles.Command cmd = bridge().poll();
        if (cmd != null) handle(server, cmd);

        if (frozen) {
          server.getConnection().tick();
          server.pollTask();
          for (ServerLevel level : server.getAllLevels()) level.getChunkSource().pollTask();
          if (frozen) bridge().awaitFrozenCommand();
        }
      } while (frozen && server.isRunning() && !WorldAccess.closing());
    } catch (Exception ex) {
      serverLoopFailure(ex);
    }
  }

  private void serverLoopFailure(Exception ex) {
    frozen = WorldAccess.zoneProjection() == null;
    if (!frozen) WorldAccess.fail(ex.toString());
    boolean report = true;
    try {
      report = !ex.toString().equals(bridge().diagnostics.put("serverLoopError", ex.toString()));
      bridge().heartbeat();
    } catch (Exception ignored) {
    }
    if (report) NexusLog.ERROR.log("serverLoopError "+ex,ex);
  }

  private void fenceZoneSource(MinecraftServer server, boolean sealing) throws Exception {
    if (zoneSourceFenced) return;
    if (frozen || !WorldAccess.mayPublish() || WorldAccess.zoneProjection() != null)
      throw new java.io.IOException("主区原生模拟正在交接或尚未就绪");
    var source = player(server);
    if (sealing) EnvironmentTransfer.requireTransferable(source);
    zoneSourceFenced = frozen = true;
    requestClientHold(null);
    HandoffFence.drain(server, ModernPlatform.connection(source));
  }

  static void zoneBoundaryNotice(ServerPlayer player) {
    player.displayClientMessage(ForgeBindings.text("时区暂不可进入，主区已保留边界。"), true);
  }

  void handle(MinecraftServer server, BridgeFiles.Command cmd) throws Exception {
    try {
      if (cmd.action.startsWith("zoneBox") && ZoneBoxRuntime.command(server, ZoneBoxRuntime.resident(server), cmd)) return;
      switch (cmd.action) {
        case "zoneBorderState": {
          ZoneObserverSession.blockMainBoundary(server.overworld(), "DEGRADED".equals(cmd.zoneBorderPhase) || "UNLOCKING".equals(cmd.zoneBorderPhase));
          ZoneBorderState.setColumns(cmd.zoneBorderMode, cmd.zoneBorderPhase, cmd.zoneColumns, cmd.x, cmd.z);
          bridge().status(cmd.id, "ZONE_BORDER_UPDATED", "时区边界参考线已更新");
          break;
        }
        case "zonePlayerIdentity": {
          var identity = new com.google.gson.JsonObject();
          identity.addProperty("playerUuid", player(server).getUUID().toString());
          bridge().status(cmd.id, "ZONE_PLAYER_ACK", "已确认当前原生玩家身份", identity);
          break;
        }
        case "zonePrepareSource": {
          var column = new ChunkKey(cmd.x, cmd.z);
          var level = server.overworld();
          var source = player(server);
          if (cmd.zoneActivation) {
            if (!level.players().contains(source)) throw new java.io.IOException("时区初始玩家需在原生主世界");
          }
          fenceZoneSource(server, true);
          if (cmd.zoneActivation) ZoneColumnTransition.safeMainPosition(level, source, column);
          long sealed = StreamingWorld.prepareZoneSource(level, column);
          bridge().diagnostics.put("zonePreparedRevision", sealed);
          bridge().diagnostics.put("zoneSealedSimulationTick", level.getGameTime());
          bridge().status(cmd.id, "ZONE_SOURCE_PREPARED", "主区已封存并切换到时区读取协议");
          break;
        }
        case "zoneResumeSource": {
          if (zoneSourceFenced) {
            boolean scoped = "main".equals(cmd.zoneScope);
            StreamingWorld.resumeZoneSource(server.overworld(), cmd.scopeEpoch, scoped);
            if (!scoped) StreamingWorld.saveZoneFallback(server.overworld(), player(server));
            ZoneTickSchedule.reset(server);
            zoneSourceFenced = frozen = false;
            Minecraft.getInstance().execute(() -> releaseInput(Minecraft.getInstance()));
          }
          bridge().status(cmd.id, "ZONE_SOURCE_RESUMED", "主区已恢复作用域写入");
          break;
        }
        case "zonePauseSource": {
          fenceZoneSource(server, false);
          StreamingWorld.pauseZoneSource(server.overworld());
          bridge().status(cmd.id, "ZONE_SOURCE_PAUSED", "主区已暂停作用域写入");
          break;
        }
        case "zoneCatchUp": {
          StreamingWorld.catchUpZonePreview(server.overworld(), player(server), cmd.zoneScope, cmd.scopeEpoch, cmd.zoneRevision);
          bridge().status(cmd.id, "ZONE_PREVIEW_CAUGHT_UP", "时区观察端已追平封存地形和光照");
          break;
        }
        case "zoneStageTarget": {
          if (WorldAccess.zoneProjection() == null) throw new java.io.IOException("当前实例没有常驻时区投影");
          frozen = true;
          StreamingWorld.stageZoneTarget(server.overworld(), player(server), cmd.zoneScope, cmd.scopeEpoch,
              cmd.zoneRevision, cmd.zoneSimulationTick);
          bridge().status(cmd.id, "ZONE_TARGET_STAGED", "时区原生列已安装，等待写权提交");
          break;
        }
        case "zoneStageAddition": {
          frozen = true;
          if (!WorldAccess.zoneObserver()) requestClientHold(null, false, true);
          StreamingWorld.stageZoneAddition(server.overworld(), player(server), cmd.zoneScope, cmd.scopeEpoch,
              new ChunkKey(cmd.x, cmd.z), cmd.zoneRevision, cmd.zoneSimulationTick);
          bridge().status(cmd.id, "ZONE_TARGET_STAGED", "常驻时区已预装新增列");
          break;
        }
        case "zonePauseTarget": {
          if (WorldAccess.zoneProjection() == null) throw new java.io.IOException("当前实例没有常驻时区投影");
          frozen = true;
          if (!WorldAccess.zoneObserver()) requestClientHold(null, false, true);
          var level = server.overworld();
          StreamingWorld.pauseZoneTarget(level, cmd.zoneScope);
          bridge().diagnostics.put("zoneSealedSimulationTick", level.getGameTime());
          bridge().status(cmd.id, "ZONE_TARGET_PAUSED", "常驻时区已暂停作用域写入");
          break;
        }
        case "zoneResumeTarget": {
          StreamingWorld.resumeZoneTarget(server.overworld(), cmd.zoneScope, cmd.scopeEpoch);
          ZoneTickSchedule.reset(server);
          frozen = false;
          if (!WorldAccess.zoneObserver()) Minecraft.getInstance().execute(() -> releaseInput(Minecraft.getInstance()));
          bridge().status(cmd.id, "ZONE_TARGET_ACTIVE", "常驻时区已恢复模拟");
          break;
        }
        case "zonePlayerLocation": {
          var result = StreamingWorld.zonePlayerLocation(server.overworld(), player(server), cmd.zoneFindSafe, cmd.zoneColumns);
          bridge().status(cmd.id, "ZONE_PLAYER_ACK", "已确认原生玩家位置", result);
          break;
        }
        case "zoneInstallMain": {
          if (!zoneSourceFenced) throw new java.io.IOException("主区尚未封存");
          StreamingWorld.installZoneMain(server.overworld(), player(server), cmd.zoneScope, cmd.scopeEpoch,
              new ChunkKey(cmd.x, cmd.z), cmd.zoneRevision);
          bridge().status(cmd.id, "ZONE_MAIN_MIRROR", "时区列已安装为主区只读镜像");
          break;
        }
        case "zoneRestoreMain": {
          if (!zoneSourceFenced) throw new java.io.IOException("主区尚未封存");
          StreamingWorld.restoreZoneMain(server.overworld(), player(server), cmd.zoneScope, cmd.scopeEpoch,
              new ChunkKey(cmd.x, cmd.z), cmd.zoneRevision, cmd.zoneSimulationTick, cmd.zoneRetainColumns);
          bridge().status(cmd.id, "ZONE_MAIN_RESTORED", "主区已从封存修订恢复原生列");
          break;
        }
        case "zoneSealTarget": {
          if (WorldAccess.zoneProjection() == null) throw new java.io.IOException("当前实例没有时区可封存");
          frozen = true;
          long revision = StreamingWorld.sealZoneTarget(server.overworld(), cmd.zoneScope, cmd.scopeEpoch, new ChunkKey(cmd.x, cmd.z));
          bridge().diagnostics.put("zonePreparedRevision", revision);
          bridge().diagnostics.put("zoneSealedSimulationTick", server.overworld().getGameTime());
          bridge().status(cmd.id, "ZONE_TARGET_SEALED", "时区已封存最终地形、对象及计划刻");
          break;
        }
        case "zoneVerifyMerge": {
          if (!zoneSourceFenced) throw new java.io.IOException("主区尚未冻结以接管时区");
          StreamingWorld.verifyZoneMerge(server.overworld(), cmd.zoneScope, cmd.scopeEpoch, new ChunkKey(cmd.x, cmd.z), cmd.zoneRevision);
          bridge().status(cmd.id, "ZONE_MERGE_VERIFIED", "主区已核对目标封存修订");
          break;
        }
        case "zoneStartTarget": {
          StreamingWorld.startZoneTarget(server.overworld(), cmd.zoneScope, cmd.scopeEpoch, cmd.zoneRevision);
          ZoneTickSchedule.reset(server);
          frozen = false;
          bridge().status(cmd.id, "ZONE_TARGET_ACTIVE", "时区已开始原生模拟");
          break;
        }
        case "zonePlayerSnapshot":
        case "zonePlayerRelinquish":
        case "zonePlayerRestore":
        case "zonePlayerSettle":
        case "zonePlayerCheckEvacuation":
        case "zonePlayerEvacuate":
        case "zonePlayerReleaseAfterUnlock":
        case "zonePlayerResumeAfterColumn":
        case "zonePlayerFence":
        case "zonePlayerPrepare":
        case "zonePlayerDemote":
        case "zonePlayerPromote":
        case "zonePlayerCancel":
        case "zonePlayerReady":
        case "zonePlayerResume": {
          var result = runZonePlayerCommand(server, cmd);
          bridge().status(cmd.id, "ZONE_PLAYER_ACK", "原生玩家操作已确认", result);
          break;
        }
        case "catalog":
          var catalog = ZoneLocalSession.instances();
          bridge().diagnostics.put("instances", catalog);
          bridge().diagnostics.put("instanceCount", catalog.size());
          bridge().status(cmd.id, "CATALOG", "Instance catalog available in diagnostics");
          break;
        case "reloadrules":
          CompatibilityRules.reload(CompatibilityRules.directory());
          bridge().status(cmd.id, "RULES_RELOADED", "Compatibility rules published");
          break;
        case "leaveworld":
          frozen = false;
          Minecraft.getInstance().execute(Nexus::leaveWorld);
          bridge().status(cmd.id, "WORLD_LEFT", "World session exit requested");
          break;
        case "shutdown":
          StreamingWorld.flush(server.overworld());
          frozen = false;
          Minecraft.getInstance().execute(() -> Minecraft.getInstance().stop());
          break;
        default:
          throw new IllegalArgumentException("Unknown action " + cmd.action);
      }
    } catch (Exception ex) {
      if (!cmd.action.startsWith("zonePlayer") && !cmd.action.startsWith("zoneBox") && !"select".equals(cmd.action) && !"catalog".equals(cmd.action)
          && !"playprobe".equals(cmd.action) && !"usekey".equals(cmd.action) && !"reloadrules".equals(cmd.action)) frozen = true;
      bridge().status(cmd.id, "ERROR", ex.toString());
    }
  }

  com.google.gson.JsonObject runZonePlayerCommand(MinecraftServer server, BridgeFiles.Command cmd) throws Exception {
    var player = ZoneTicketManager.hasBox(server.overworld()) ? ZoneBoxRuntime.resident(server) : player(server);
    var result = StreamingWorld.zonePlayerCommand(server.overworld(), player, cmd, () -> {
      // Boundary motion is fenced per player. A lost peer must not park the whole native server.
      HandoffFence.drain(server, ModernPlatform.connection(player), 900);
    });
    if (!zoneSourceFenced && (cmd.action.equals("zonePlayerDemote") || cmd.action.equals("zonePlayerPromote")
        || cmd.action.equals("zonePlayerResume") || cmd.action.equals("zonePlayerRestore") || cmd.action.equals("zonePlayerEvacuate"))) {
      if (frozen) ZoneTickSchedule.reset(server);
      frozen = false;
      Minecraft.getInstance().execute(() -> {
        var client = Minecraft.getInstance();
        releaseInput(client, !cmd.action.equals("zonePlayerEvacuate"));
      });
    }
    if (cmd.action.equals("zonePlayerReleaseAfterUnlock"))
      Minecraft.getInstance().execute(() -> releaseInput(Minecraft.getInstance()));
    return result;
  }

  ServerPlayer player(MinecraftServer server) {
    if (server.getPlayerList().getPlayers().size() != 1)
      throw new IllegalStateException("Epoch Nexus v0.1 requires exactly one player");
    ServerPlayer p = server.getPlayerList().getPlayers().get(0);
    int horizontalLimit = 30000000;
    if (p.getX() < -horizontalLimit
        || p.getX() >= horizontalLimit
        || p.getZ() < -horizontalLimit
        || p.getZ() >= horizontalLimit
        || !Double.isFinite(p.getY()))
      throw new IllegalStateException("Player position is outside the supported terrain range");
    return p;
  }

 Snapshot captureRecovery(MinecraftServer server, ServerPlayer p) throws Exception {
    ServerLevel level = server.overworld();
    Snapshot s = new Snapshot();
    s.playerUuid = p.getUUID().toString();
    s.playerAlive = p.getHealth()>0;
    StreamingWorld.configureSnapshot(level, s, p.getX(), p.getZ());
    s.dimension = ForgeBindings.level(p).dimension().location().toString();
    s.version = VERSION;s.sourceInstance = com.nobodiiiii.nexus.bridge.Appearance.instance();
    s.x = p.getX();
    s.y = p.getY();
    s.z = p.getZ();
    s.yaw = p.getYRot();
    s.pitch = p.getXRot();
    s.gameTime = level.getGameTime();
    s.dayTime = level.getDayTime();
    s.inventory = ItemTransfer.inventory(p.getInventory());
    s.selectedSlot = p.getInventory().selected;
    EnvironmentTransfer.capture(server,level,p,s);
    NativePearlPlayerDeath.capture(p,s);
    return s;
  }

  void restoreRecovery(MinecraftServer server, Snapshot s) throws Exception {
    s.validate();
    ServerPlayer p=player(server); ServerLevel level=server.overworld();
    s.requirePearlPlayer(p.getUUID());
    s.requirePearlDeathVersion(VERSION);
    NativePearlPlayerDeath.requireSafeRestore(p,s);
    ServerLevel target = ForgeBindings.dimension(server, s.dimension);
    if (target==null) throw new java.io.IOException("Destination dimension is unavailable: " + s.dimension);
    // Entity.load permits flight and falling beyond the block storage limits.
    double y = net.minecraft.util.Mth.clamp(s.y, -2.0E7D, 2.0E7D);
    EnvironmentTransfer.Prepared environment=EnvironmentTransfer.prepare(server,level,p,s);
    Tag inventoryTag =
        new TagParser(new com.mojang.brigadier.StringReader(s.inventory)).readValue();
    if (!(inventoryTag instanceof ListTag))
      throw new IllegalArgumentException("Inventory must be an NBT list");
    inventoryTag = ItemTransfer.decodeList((ListTag) inventoryTag, ItemTransfer.destination(target));
    validateInventory((ListTag) inventoryTag);
    server.getWorldData().overworldData().setGameTime(s.gameTime);
    DragonFightTransfer.stage(server,environment.extra.dragonFight);
    StreamingWorld.prepareRecovery(target,s);

    level.setDayTime(s.dayTime);
    p.teleportTo(target, s.x, y, s.z, s.yaw, s.pitch);
    p.getInventory().load((ListTag) inventoryTag);
    p.getInventory().selected = s.selectedSlot;
    p.inventoryMenu.broadcastChanges();
    p.connection.send(
        new net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket(s.selectedSlot));
    p.connection.send(
        new net.minecraft.network.protocol.game.ClientboundSetTimePacket(
            s.gameTime,
            s.dayTime,
            level.getGameRules().getBoolean(net.minecraft.world.level.GameRules.RULE_DAYLIGHT)));
    EnvironmentTransfer.apply(server,level,p,s,environment);
    EnvironmentTransfer.restoreActivity(target,p,s);
    NativePearlPlayerDeath.restore(p,s);
  }

  static void validateInventory(ListTag inventory) {
    validateInventory(inventory,null);
  }

  static void validateInventory(ListTag inventory, Container storage) {
    InventorySlots slots = new InventorySlots(true);
    for (Tag element : inventory) {
      if (!(element instanceof CompoundTag))
        throw new IllegalArgumentException("Inventory entries must be compounds");
      CompoundTag expected = ((CompoundTag) element).copy();
      if (!expected.contains("Slot", 1))
        throw new IllegalArgumentException("Player inventory Slot must be a byte");
      slots.claim(expected.getByte("Slot"));
      if (storage != null && (expected.getByte("Slot") & 255) >= storage.getContainerSize())
        throw new IllegalArgumentException("Inventory slot outside native container");
      expected.remove("Slot"); // Inventory handles the location independently of ItemStack NBT.
      ItemStack decoded = ModernPlatform.parse(expected.copy());
      if (storage != null && decoded.getCount() > ModernPlatform.stackLimit(storage,decoded))
        throw new IllegalArgumentException("Native container would truncate inventory stack");
      CompoundTag restored = ModernPlatform.save(decoded);
      if (!preservesNbt(expected, restored))
        throw new IllegalArgumentException(
            "Inventory item cannot be preserved in " + VERSION + ": " + expected.getString("id"));
    }
  }

  static boolean preservesNbt(Tag expected, Tag actual) {
    if (actual == null) return false;
    if (expected instanceof CompoundTag) {
      if (!(actual instanceof CompoundTag)) return false;
      CompoundTag wanted = (CompoundTag) expected, got = (CompoundTag) actual;
      for (String key : wanted.getAllKeys())
        if (!preservesNbt(wanted.get(key), got.get(key))) return false;
      return true;
    }
    if (expected instanceof ListTag) {
      if (!(actual instanceof ListTag)) return false;
      ListTag wanted = (ListTag) expected, got = (ListTag) actual;
      if (wanted.size() != got.size()) return false;
      for (int index = 0; index < wanted.size(); index++)
        if (!preservesNbt(wanted.get(index), got.get(index))) return false;
      return true;
    }
    if (expected instanceof NumericTag && actual instanceof NumericTag) {
      try {
        return new java.math.BigDecimal(((NumericTag) expected).getAsNumber().toString())
            .compareTo(new java.math.BigDecimal(((NumericTag) actual).getAsNumber().toString())) == 0;
      } catch (NumberFormatException invalid) {
        return expected.equals(actual);
      }
    }
    return expected.equals(actual);
  }
}
