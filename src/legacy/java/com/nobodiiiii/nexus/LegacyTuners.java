package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import static com.nobodiiiii.nexus.LegacyControls.control;

/** The same area selection and confirmation plan drive all native tuner screens. */
final class LegacyTuners {
    private final LegacyRuntime runtime;
    private final Minecraft mc;
    private final ZoneTunerSelection selection = new ZoneTunerSelection(0,256,I18n::format);
    final ZoneCreation creation = new ZoneCreation();
    private final LegacyOutlines lines = new LegacyOutlines();

    LegacyTuners(LegacyRuntime runtime) { this.runtime = runtime; mc = runtime.mc; }
    private EntityPlayer player() { return LegacyBindings.clientPlayer(mc); }
    private static Vec3 vector(Point p) { return new Vec3(p.x(),p.y(),p.z()); }
    private Vec3 look() { return vector(ZoneUse.direction(player().rotationYaw,player().rotationPitch)); }
    private Vec3 eye() { return vector(LegacyInteraction.eye(player())); }

    private void aim() {
        selection.aim(eye(),look(),control(),(from,to) -> LegacyActions.trace(mc,from,to));
    }
    private void dimensions() {
        ZoneBounds b = selection.draft();
        runtime.input.tip("tuner.size",b.maxX-b.minX,b.maxY-b.minY,b.maxZ-b.minZ,b.carrierColumns().size());
    }
    void reset() { selection.reset(); }
    void clear() { creation.clear(); selection.reset(); lines.close(); }
    void poll() {
        if (!creation.pending() || player() == null) return;
        ZoneCreation.Notice notice = creation.poll(ZonePanelService.Endpoint.capture(runtime.home,player().getUniqueID()),
            selection.draft(), selection::reset);
        if (notice != null) LegacyActions.message(mc,I18n.format(notice.key(),notice.failure()));
    }

    static boolean area(EntityPlayer p) {
        if (!Features.AREA_TUNER) return false;
        ItemStack item = LegacyActions.item(p,LegacyInteraction.offhand(p));
        return !LegacyStacks.empty(item) && item.getItem() == LegacyContent.AREA;
    }

    boolean wheel(int amount) {
        if (!Features.ZONE_AREA || amount == 0 || mc.currentScreen != null || player() == null || !area(player()) || !control()) return false;
        aim();
        if (!selection.scroll(true,amount / 120.0)) return false;
        if (!selection.reason().isEmpty()) runtime.input.tip("tuner.rejected",selection.reason());
        else if (selection.draft() == null) runtime.input.tip("tuner.distance",selection.freeRange());
        else dimensions();
        return true;
    }

    boolean holdingTool() {
        EntityPlayer player = player();
        ItemStack item = LegacyActions.item(player,LegacyInteraction.offhand(player));
        return area(player) || Features.CHUNK_TUNER && !LegacyStacks.empty(item) && item.getItem() == LegacyContent.CHUNK;
    }

    boolean click() {
        EntityPlayer player = player();
        ItemStack item = LegacyActions.item(player,LegacyInteraction.offhand(player));
        boolean area = area(player);
        if (!area && (!Features.CHUNK_TUNER || LegacyStacks.empty(item) || item.getItem() != LegacyContent.CHUNK)) return false;
        boolean shift = player.isSneaking();
        if (creation.pending() && (!area || !shift)) {
            LegacyActions.message(mc,I18n.format(creation.hint()));
            return true;
        }
        if (!shift || !area) ZoneLocalSession.startMain();
        if ((!area || !shift && selection.state() == ZoneTunerSelection.State.IDLE) && existing(area)) return true;
        if (area && !Features.ZONE_AREA) { runtime.input.tip("gui.disabled"); return true; }
        if (!area) {
            ChunkKey chunk = new ChunkKey(player.chunkCoordX,player.chunkCoordZ);
            LegacyPick hit = LegacyActions.client(mc);
            ChunkKey clicked = hit == null || hit.entity != null ? null : new ChunkKey(hit.x() >> 4,hit.z() >> 4);
            plan(ZoneBounds.fullColumn(chunk,0,256),true,null,clicked);
            return true;
        }
        if (!shift) aim();
        ZoneTunerSelection.Result result = selection.rightClick(shift);
        switch (result.action()) {
            case FIRST_SET: runtime.input.tip("tuner.first"); break;
            case LOCKED: dimensions(); break;
            case CLEARED: runtime.input.tip("tuner.clear"); break;
            case REJECTED: runtime.input.tip("tuner.rejected",result.reason()); break;
            case OPEN_CONFIRM_UI: plan(result.draft(),false,null,null); break;
        }
        return true;
    }

    private BlockBoxManifest manifest() {
        LegacyWorld world = runtime.server;
        if (world != null && world.box != null && !world.box.archived()) return world.box.manifest();
        ZoneCoordinator main = ZoneLocalSession.main();
        if (main != null) return main.box();
        ZoneBorderState.Box box = ZoneBorderState.box();
        return box == null ? null : box.manifest();
    }

    private boolean existing(boolean area) {
        BlockBoxManifest current = manifest();
        if (current == null) return false;
        ZoneBounds bounds = current.bounds().terrain();
        EntityPlayer p = player();
        ZoneBounds part = bounds.partAt(p.posX,LegacyPlayers.feet(p),p.posZ);
        Vec3 eye = eye(), direction = look();
        LegacyPick hit = LegacyActions.client(mc);
        if (hit != null && hit.entity != null) hit = null;
        if (area && control()) {
            Vec3 point = eye.scaledAdd(direction,selection.freeRange());
            part = bounds.partAt(point.x,point.y,point.z);
        } else if (part == null) {
            double range = hit != null ? hit.point.distance(LegacyInteraction.eye(p)) + 1e-5
                : area ? ZoneTunerSelection.RAY_RANGE : ZoneInteractionRules.MAX_REACH;
            part = ZoneTunerSelection.pick(bounds,eye,direction,range);
        } else if (hit != null) {
            ZoneBounds looked = bounds.partAt(hit.x(),hit.y(),hit.z());
            if (looked != null || area) part = looked;
        }
        if (part == null) return false;
        plan(part,part.isChunkPart(),current.zoneId(),null);
        return true;
    }

    void plan(ZoneBounds bounds, boolean chunk, java.util.UUID existing, ChunkKey clicked) {
        mc.displayGuiScreen(new LegacyPanel(runtime,bounds,new ZoneTunerPlan(bounds,chunk,existing,clicked),false));
    }

    void draw(float partial) {
        Entity view = LegacyBindings.view(mc);
        if (view == null || player() == null || !ZoneLocalSession.ownsNativePlayer()) return;
        ZoneBorderState.Box box = ZoneBorderState.box();
        ZoneTunerSelection.Preview preview = null;
        if (Features.ZONE_AREA && mc.currentScreen == null && area(player())) {
            aim();
            preview = selection.preview();
        }
        if (box != null || preview != null)
            LegacyView.outlines(runtime,lines,box == null ? null : box.manifest(),preview,view,partial);
    }
}
