package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;

/** One command/state machine for every native store. The owning server thread executes each callback. */
public final class BoxLifecycle {
    private BoxLifecycle() {}

    public interface Mount extends BoxMigration.Side {
        boolean nativeReady();
        boolean projectionReady();
        String migrationIssue();
        default String progress() { return null; }
        void admit(boolean allowed);
        default void finishSaving() throws IOException {}
        default boolean archived() { return manifest().state() == BlockBoxManifest.State.ARCHIVED; }
        default void transition(BlockBoxManifest.State next) throws IOException {
            requireThread();
            if (special() || !(next == BlockBoxManifest.State.ACTIVE && manifest().state() == BlockBoxManifest.State.DEGRADED
                    || next == BlockBoxManifest.State.DEGRADED && manifest().state() == BlockBoxManifest.State.ACTIVE))
                throw new IOException("无效的方块盒联机状态转换");
            BoxMigration.phase(this, next);
        }
    }

    public interface NativeSide {
        boolean hasPlayer();
        default boolean peerControls(long epoch, long revision) { return false; }
        void closeInteractions() throws Exception;
        void prepare(ZoneBounds part, ZoneBounds after) throws Exception;
        void promote() throws Exception;
        void border(String mode);
        JsonObject player(boolean recover) throws Exception;
        void release() throws Exception;
    }

    public static void command(BridgeFiles bridge, BridgeFiles.Command cmd, Mount box, NativeSide nativeSide) throws Exception {
        if (box == null || !ZoneProtocol.scope(box.manifest().zoneId()).equals(cmd.zoneScope) || box.manifest().scopeEpoch() != cmd.scopeEpoch)
            throw new IOException("本机没有匹配的方块盒原生挂载");
        JsonObject result = status(box);
        switch (cmd.action) {
            case "zoneBoxMountMain" -> box.admit(false);
            case "zoneBoxPromoteTerrain" -> {
                if (box.special() || box.manifest().state()!=BlockBoxManifest.State.ACTIVE || !box.projectionReady())
                    throw new IOException("切换地形生成端需要在线的原生时区");
                nativeSide.promote();
            }
            case "zoneBoxStatus" -> {
                result.addProperty("refusal",BoxMigration.refusal(box));
                result.addProperty("layoutRevision",box.manifest().layoutRevision());
            }
            case "zoneBoxCheckpoint" -> {
                if (box.special() || box.manifest().state() != BlockBoxManifest.State.ACTIVE)
                    throw new IOException("只有主端可以发起在线保存");
                box.finishSaving();
            }
            case "zoneBoxResumeDeclined" -> result.addProperty("localConflict",BoxMigration.resumeDeclined(box));
            case "zoneBoxEdit" -> {
                if (box.special() || !nativeSide.hasPlayer() || WorldAccess.zoneObserver()
                    && (!cmd.zoneActivation || !nativeSide.peerControls(cmd.zonePlayerEpoch, cmd.zoneRevision))
                    || cmd.zoneRevision != box.manifest().layoutRevision()) throw new IOException("时区范围或玩家写权已变化");
                var part = ZoneBounds.readGeometry(cmd.zonePart);
                var next = box.manifest().edit(part, cmd.zoneActivation);
                nativeSide.closeInteractions();
                if (cmd.zoneActivation) nativeSide.prepare(part, next.bounds().playerSpace());
                nativeSide.promote();
                try {
                    BoxMigration.beginEdit(box, next);
                    box.admit(false);
                } catch (RegionEdit.RetainedBalance retained) {
                    result=status(box);
                    result.addProperty("retainedBalance",retained.getMessage());
                }
            }
            case "zoneBoxActivatePeer" -> {
                if (!box.special() || !box.nativeReady()) throw new IOException("方块盒客端尚未加载");
                WorldAccess.activateZone();
                box.admit(true);
                nativeSide.border(cmd.zoneBorderMode);
            }
            case "zoneBoxBorder" -> {
                if (!box.special()) throw new IOException("原生客端边框命令的目标不符");
                nativeSide.border(cmd.zoneBorderMode);
            }
            case "zoneBoxOnline" -> {
                if (box.special()) throw new IOException("主端负责激活方块盒");
                if (box.manifest().state() == BlockBoxManifest.State.DEGRADED) box.transition(BlockBoxManifest.State.ACTIVE);
                if (box.manifest().state() != BlockBoxManifest.State.ACTIVE || !box.projectionReady())
                    throw new IOException("方块盒占位投影尚未同步");
                box.admit(true);
            }
            case "zoneBoxDegrade" -> {
                if (box.manifest().state() == BlockBoxManifest.State.ACTIVE) box.transition(BlockBoxManifest.State.DEGRADED);
                box.admit(false);
            }
            case "zoneBoxSafe", "zoneBoxRecover" -> {
                if (!nativeSide.hasPlayer() || box.special()) throw new IOException("需要原生主端玩家");
                try { result = nativeSide.player(cmd.action.equals("zoneBoxRecover")); }
                catch (LiveMount.PlayerSavePending retry) {
                    if (!cmd.action.equals("zoneBoxRecover")) throw retry;
                    result = AtomicFiles.objectOf("playerSavePending",true);
                }
            }
            case "zoneBoxCloseInteractions" -> nativeSide.closeInteractions();
            case "zoneBoxCancelCreate" -> BoxMigration.cancelCreating(box);
            case "zoneBoxReleaseMain" -> {
                if (box.special() || !box.archived()) throw new IOException("仅归档完成后释放主端控制");
                nativeSide.release();
                WorldAccess.zoneBoundaryBlocked(false);
            }
            case "zoneBoxUnlock" -> {
                if (!box.manifest().bounds().generated().isEmpty()) throw new IOException("请逐列迁回原生生成的时区");
                if (!nativeSide.hasPlayer() || WorldAccess.zoneObserver()) throw new IOException("先将玩家迁回原生主世界");
                nativeSide.closeInteractions();
                BoxMigration.beginUnlock(box);
                box.admit(false);
            }
            default -> throw new IOException("未知方块盒操作 " + cmd.action);
        }
        bridge.status(cmd.id, "ZONE_BOX_ACK", "方块盒原生操作已确认", result);
    }

    public static JsonObject status(Mount box) {
        String problem=box.migrationIssue();
        var result=AtomicFiles.objectOf("state",box.manifest().state().name(),"ready",box.projectionReady(),
            "problem",problem==null ? "" : problem);
        if (problem==null) {
            String progress=box.progress();
            if (progress!=null) result.addProperty("progress",progress);
        }
        return result;
    }

}
