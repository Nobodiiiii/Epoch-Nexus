package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.*;

import java.util.UUID;

/** Native geometry and authority for one interaction. Ordinary world rays pass
 * through unchanged. Grid rays are clipped on the side that owns the transform. */
final class ZoneInteractionSpace {
    private ZoneInteractionSpace() {}

    private static ZoneUse.Point point(Vec3 v) { return new ZoneUse.Point(v.x, v.y, v.z); }
    private static Vec3 vector(ZoneUse.Point p) { return new Vec3(p.x(), p.y(), p.z()); }

    record Ray(Vec3 eye, Vec3 look, double blockReach, double entityReach, double blocker) {
        double limit() { return Math.max(blockReach, entityReach); }
        Vec3 end() { return eye.add(look.scale(limit())); }
    }

    static Ray ray(ZoneUse.Ray input) {
        return new Ray(vector(input.eye()),vector(input.look()),input.blockReach(),input.entityReach(),input.blocker());
    }

    record Pick(ZoneInteractionFrame frame, ZoneUse.Ray input, HitResult obstruction, BlockHitResult support,
                boolean resolvedLocal) {}

    static Pick clip(ServerLevel level, ServerPlayer player, ZoneInteractionLook aim, UUID grid, BlockPos selected, BlockHitResult cursor,
                     boolean box, boolean blockUse, boolean needsSupport) {
        if (grid != null && !box) return null;
        boolean bound = grid != null && boundCell(level, selected, grid);
        boolean physical = grid != null && !MovingPlots.enabled();
        var frame = new ZoneInteractionFrame(grid, physical, bound || physical ? selected.asLong() : null);
        double blocks = ZoneNativeInteraction.blockReach(player), entities = ZoneNativeInteraction.entityReach(player);
        if (!(blocks > 0 || entities > 0)) return null;
        var eye = player.getEyePosition();
        var look = aim.ray();
        var origin = player.position();
        var ray = new Ray(eye, look, blocks, entities, Double.POSITIVE_INFINITY);
        if (frame.localRay()) {
            var local = plotRay(level, player, ray, grid, selected);
            if (local == null) return null;
            origin = vector(local.origin());
            eye = vector(local.eye());
            look = vector(local.look());
            aim = new ZoneInteractionLook(local.yaw(), local.pitch());
            ray = new Ray(eye, look, blocks, entities, Double.POSITIVE_INFINITY);
        }
        var obstruction = pick(level, player, ray);
        double limit = obstruction == null ? ray.limit()+1 : eye.distanceTo(obstruction.getLocation());
        if (cursor instanceof ModernTerrain.ProjectedHit && MovingPlots.enabled()) {
            // The ordinary block scan uses storage coordinates. A nearer moving
            // surface also bounds this ray, but cannot inherit an unbound click.
            var hit=level.clip(ModernTerrain.ownedOutline(level,eye,ray.end(),ClipContext.Fluid.NONE,player));
            var pose=MovingPlots.pose(level,hit);
            if (pose!=null) {
                double distance=eye.distanceTo(pose.global(hit.getLocation()));
                if (distance<=limit) {
                    limit=distance;
                    obstruction=null;
                }
            }
        }
        var input = new ZoneUse.Ray(point(origin),point(eye),point(look),aim.yaw(),aim.pitch(),blocks,entities,limit);
        BlockHitResult support = null;
        if (box && blockUse) {
            if (cursor!=null && !frame.moving()) {
                if (!input.reachesCell(selected.getX(),selected.getY(),selected.getZ())
                        || ZoneTicketManager.ownsPosition(level,selected)) return null;
                if (cursor instanceof ModernTerrain.ProjectedHit projected) {
                    var session=BlockBoxWorldStore.session(level);
                    if (session==null || session.manifest().layoutRevision()!=projected.layout) return null;
                    support=ZoneInteractionFrame.resolveProjection(player,level,input,session::owns,
                        obstruction instanceof BlockHitResult block ? block : null,ModernTerrain.RemoteHit::new);
                    if (support==null) return null;
                } else support=cursor;
            } else if (!frame.moving()) {
                if (selected!=null) {
                    if (!(obstruction instanceof BlockHitResult block) || !selected.equals(block.getBlockPos())) return null;
                    support=block;
                }
            } else if (!physical) {
                var hit = pickBlock(level,player,ray,false);
                if (hit != null && hit.getType() == HitResult.Type.BLOCK
                        && eye.distanceTo(hit.getLocation()) <= blocks && eye.distanceTo(hit.getLocation()) <= limit + .001)
                    support = hit;
            } else if (needsSupport) {
                // A preview never grants a write. Keep the host's verified local
                // pose for the support callback and a possible returned item.
                var picked = ZoneWorld.clipSpace(player,level,false,input.eye(),point(ray.end()),false,true,
                    key -> NativeBodies.motionSample(key,player));
                if (picked == null || !picked.block() || !grid.equals(picked.space()) || picked.cell()!=selected.asLong()) return null;
                boolean here = owns(frame, BlockBoxWorldStore.session(level), selected);
                if (here && !boundCell(level,selected,grid)) return null;
                var hit = new MovingPlots.SpaceHit(picked, here);
                if (!ZoneInteractionRules.admits(eye.distanceTo(hit.getLocation()),blocks,limit)) return null;
                var start = picked.localEye();
                var dir = picked.localLook();
                frame.pose = ZoneInteractionFrame.upright(new ZoneUse.Point(start.x(),start.y(),start.z()),
                    new ZoneUse.Point(dir.x(),dir.y(),dir.z()),eye.y-player.getY(),blocks,entities,limit);
                support = hit.local;
            }
        }
        return new Pick(frame,input,obstruction,support,cursor instanceof ModernTerrain.ProjectedHit && support==obstruction);
    }

    static boolean owns(ZoneInteractionFrame frame, BlockBoxWorldStore.Session box, BlockPos support) {
        return frame.physical ? box.owns(support,frame.id) : box.owns(support);
    }

    // A returned receipt carries an explicit space even on its spatial host.
    static boolean ownsSupport(ZoneInteractionFrame frame, BlockBoxWorldStore.Session box, BlockPos support) {
        return frame.moving() ? box.owns(support,frame.id) : box.owns(support);
    }

    static boolean matches(ZoneInteractionFrame frame, ServerLevel level, HitResult hit) {
        if (frame.cell == null) return true;
        var cell = BlockPos.of(frame.cell);
        return hit instanceof BlockHitResult block && cell.equals(block.getBlockPos())
            && (frame.physical || boundCell(level,cell,frame.id));
    }

    static boolean stillValid(ZoneInteractionFrame frame, ServerLevel level, BlockPos cell) {
        if (!frame.moving()) return true;
        if (frame.physical) return frame.id.equals(MovingPlots.id(level,new ChunkPos(cell)));
        return boundCell(level,cell,frame.id);
    }

    static boolean reserve(ZoneInteractionFrame frame, BlockBoxWorldStore.Session box, UUID id, ServerPlayer player,
                           BlockPos support, long at, long revision, boolean returned,JsonObject request) {
        var cell = BlockPos.of(at);
        if (!MovingPlots.allowPlacement(box.level(),frame.id,support,cell)) return false;
        // An unsuccessful first reserve must still release the layout fence.
        if (!frame.reserving) frame.reserving = !returned && box.waitingForReceipt() || box.singleBlocks().begin(id,revision);
        return frame.reserving && box.singleBlocks().reserve(id,player,cell,revision,frame.id,ZonePlacementLease.expected(request));
    }

    static ZoneUse.Ray incoming(ZoneInteractionFrame frame, ServerLevel level, ServerPlayer player,
                                ZoneUse.Ray ray, BlockPos cell, boolean senderSupport) {
        return frame.physical ? incomingRay(level,player,ray,frame.id,cell,senderSupport) : ray;
    }

    static boolean updatePose(ZoneInteractionFrame frame, ServerLevel level, BlockPos cell, ZoneUse.Point feet, ZoneUse.Ray ray) {
        if (!frame.moving()) return true;
        frame.physicalOrigin = feet;
        if (frame.physical) {
            var pose = MovingPlots.pose(level,cell.getX(),cell.getZ());
            if (pose == null || !stillValid(frame,level,cell)) return false;
            ray = localRay(pose,vector(ray.eye()),vector(ray.look()),ray.eye().y()-feet.y(),ray.blockReach(),ray.entityReach(),ray.blocker());
        }
        frame.pose = ray;
        return true;
    }

    static BlockHitResult repeat(ZoneInteractionFrame frame, ServerLevel level, ServerPlayer player, ZoneUse.Ray input) {
        var local = incoming(frame,level,player,input,null,false);
        if (local == null || !(pickRemote(level,player,ray(local)) instanceof BlockHitResult next)
                || !level.mayInteract(player,next.getBlockPos())) return null;
        if (!frame.moving() && MovingPlots.id(level,new ChunkPos(next.getBlockPos()))!=null) return null;
        return stillValid(frame,level,next.getBlockPos()) ? next : null;
    }

    private static MovingPlots.Pose sourcePose(ZoneLoanSource<ServerPlayer> open, ServerLevel level) {
        int x = (int)Math.floor(open.origin.x()), z = (int)Math.floor(open.origin.z());
        var pose = MovingPlots.pose(level,x,z);
        return pose != null && open.frame.id.equals(MovingPlots.id(level,new ChunkPos(x>>4,z>>4))) ? pose : null;
    }

    /** Movement limits for a menu are relative to the original grid. */
    static ZoneUse.Point currentEye(ZoneLoanSource<ServerPlayer> open, ServerLevel level) {
        var eye = open.player.getEyePosition();
        if (!open.frame.localRay()) return point(eye);
        var pose = sourcePose(open,level);
        return pose == null ? null : point(pose.local(eye));
    }

    static JsonObject hold(ZoneLoanSource<ServerPlayer> open, ServerLevel level, ZoneInteractionLook aim) {
        var player = open.player;
        var basis = ZoneUse.Ray.read(open.request);
        var ray = new Ray(player.getEyePosition(),aim.ray(),basis.blockReach(),basis.entityReach(),Double.POSITIVE_INFINITY);
        var frame = open.frame;
        var sample=frame.localRay() ? plotRay(level,player,ray,frame.id,frame.cell==null ? null : BlockPos.of(frame.cell))
            : live(level,player,ray,aim,true);
        return sample==null ? null : frame.heartbeat(sample,open.epoch,point(player.position()));
    }

    private static ZoneUse.Ray live(ServerLevel level, ServerPlayer player, Ray ray, ZoneInteractionLook aim, boolean clip) {
        var hit = clip ? pick(level,player,ray) : null;
        double limit = hit == null ? ray.limit()+1 : ray.eye.distanceTo(hit.getLocation());
        return new ZoneUse.Ray(point(player.position()),point(ray.eye),point(ray.look),aim.yaw(),aim.pitch(),
            ray.blockReach,ray.entityReach,limit);
    }

    static void sendUsePose(ZoneLoanSource<ServerPlayer> open, ServerLevel level, boolean repeat) {
        var player = open.player;
        var basis = ZoneUse.Ray.read(open.request);
        var aim = ZoneInteractionLook.capture(player);
        var ray = new Ray(player.getEyePosition(),aim.ray(),basis.blockReach(),basis.entityReach(),Double.POSITIVE_INFINITY);
        ZoneUse.Ray live;
        ZoneUse.Point feet = null;
        if (open.frame.localRay()) {
            var pose = sourcePose(open,level);
            if (pose == null) { open.cancel(); return; }
            live = localRay(pose,ray.eye,ray.look,ray.eye.y-player.getY(),ray.blockReach,ray.entityReach,ray.limit()+1);
            feet = point(player.position());
            if (repeat) {
                var checked = plotRay(level,player,ray,open.frame.id,null);
                if (checked == null) repeat = false;
                else live = checked;
            }
        } else live = live(level,player,ray,aim,repeat);
        ZoneHeldUse.pose(open,live,repeat,ZonePlayerKinematics.capture(player),feet);
    }

    /** The host re-clips the physical ray on its server thread before changing coordinates.
     * The borrowed player stands upright in the peer's frame, with its eye on the same ray. */
    static ZoneUse.Ray localRay(MovingPlots.Pose pose, Vec3 eye, Vec3 look, double eyeHeight,
                                double blockReach, double entityReach, double blocker) {
        var start = pose.local(eye);
        var direction = pose.local(eye.add(look)).subtract(start).normalize();
        return localRay(start,direction,eyeHeight,blockReach,entityReach,blocker);
    }

    private static ZoneUse.Ray localRay(Vec3 start, Vec3 direction, double eyeHeight,
                                        double blockReach, double entityReach, double blocker) {
        return ZoneInteractionFrame.upright(point(start),point(direction),eyeHeight,blockReach,entityReach,blocker);
    }

    static boolean boundCell(ServerLevel level,BlockPos pos,UUID space) {
        var box=BlockBoxWorldStore.session(level);
        return box!=null && !box.archived() && space.equals(box.manifest().boundSpace(pos.asLong()));
    }

    private static ZoneUse.Ray plotRay(ServerLevel level, ServerPlayer player, Ray physical, UUID expected,BlockPos selected) {
        var hit = level.clip(ModernTerrain.ownedOutline(level,physical.eye,physical.end(),ClipContext.Fluid.NONE,player));
        if (selected!=null && !selected.equals(hit.getBlockPos())) return null;
        var pose = MovingPlots.pose(level, hit);
        if (pose == null || !expected.equals(MovingPlots.id(level, new ChunkPos(hit.getBlockPos())))) return null;
        double distance = physical.eye.distanceTo(pose.global(hit.getLocation()));
        var obstruction = pick(level, player, physical);
        if (distance > physical.blockReach || obstruction != null
                && physical.eye.distanceTo(obstruction.getLocation()) + .001 < distance) return null;
        var local = localRay(pose,physical.eye,physical.look,physical.eye.y-player.getY(),
            physical.blockReach,physical.entityReach,physical.limit()+1);
        var ray = new Ray(vector(local.eye()), vector(local.look()), physical.blockReach, physical.entityReach, Double.POSITIVE_INFINITY);
        var first = pickBlock(level,player,ray,false);
        if (first == null || !first.getBlockPos().equals(hit.getBlockPos()) || ray.eye.distanceTo(first.getLocation()) > ray.blockReach)
            return null;
        var block = pickBlock(level,player,ray,true);
        double limit = block == null ? ray.limit()+1 : ray.eye.distanceTo(block.getLocation());
        return new ZoneUse.Ray(local.origin(),local.eye(),local.look(),local.yaw(),local.pitch(),ray.blockReach,ray.entityReach,limit);
    }

    // Re-clip on the spatial host before switching the borrowed player's pose
    // or claiming the inventory. A support owned by the sender needs a binding.
    private static ZoneUse.Ray incomingRay(ServerLevel level,ServerPlayer player,ZoneUse.Ray physical,UUID space,BlockPos cell,
                                           boolean senderSupport) {
        var eye=vector(physical.eye());
        var look=vector(physical.look());
        var ray=new Ray(eye,look,physical.blockReach(),physical.entityReach(),physical.blocker());
        var hit=level.clip(ModernTerrain.ownedOutline(level,eye,ray.end(),ClipContext.Fluid.NONE,player));
        // A different cell cannot inherit this click even if the plot moved.
        if (hit.getType()!=HitResult.Type.BLOCK || cell!=null && !cell.equals(hit.getBlockPos())) return null;
        cell=hit.getBlockPos();
        if (ZoneTicketManager.ownsPosition(level,cell)==senderSupport
                || senderSupport && !boundCell(level,cell,space)
                || !space.equals(MovingPlots.id(level,new ChunkPos(cell)))) return null;
        var pose=MovingPlots.pose(level,hit);
        if (pose==null) return null;
        double distance=eye.distanceTo(pose.global(hit.getLocation()));
        var blocker=pickRemote(level,player,ray);
        if (!ZoneInteractionRules.admits(distance,ray.blockReach,ray.blocker)
                || blocker!=null && eye.distanceTo(blocker.getLocation())+.001<distance) return null;
        return localRay(pose,eye,look,eye.y-physical.origin().y(),ray.blockReach,ray.entityReach,
            senderSupport ? pose.local(eye).distanceTo(hit.getLocation()) : ray.blocker);
    }

    static HitResult pickRemote(ServerLevel level, ServerPlayer player, Ray ray) {
        return pick(level, player, ray, Features.ENTITY);
    }

    private static HitResult pick(ServerLevel level, ServerPlayer player, Ray ray) {
        return pick(level, player, ray, true);
    }

    private static HitResult pick(ServerLevel level, ServerPlayer player, Ray ray, boolean entities) {
        var end = ray.end();
        var block = pickBlock(level, player, ray, true);
        double blockDistance = block == null ? Double.POSITIVE_INFINITY : ray.eye.distanceTo(block.getLocation());
        var entity = !entities || ray.entityReach <= 0 ? null : ProjectileUtil.getEntityHitResult(level, player, ray.eye, end, new AABB(ray.eye, end).inflate(1),
            other -> other.isPickable() && !other.isSpectator() && ZoneObserverSession.permitsSimulation(other)
                && (ModernTerrain.nativeMob(other) || ZoneTicketManager.ownsPosition(level, other.getRootVehicle().blockPosition())));
        if (entity != null && ZoneInteractionRules.admits(ray.eye.distanceTo(entity.getLocation()), ray.entityReach,
            Math.min(ray.blocker, blockDistance))) return entity;
        if (block != null && ZoneInteractionRules.admits(blockDistance, ray.blockReach, ray.blocker)) return block;
        return null;
    }

    static BlockHitResult pickBlock(ServerLevel level, ServerPlayer player, Ray ray, boolean own) {
        var end = ray.end();
        var context = new ClipContext(ray.eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player);
        return BlockGetter.traverseBlocks(ray.eye, end, context, (clip, pos) -> {
            if (own && !ZoneTicketManager.ownsPosition(level, pos) || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null)
                return null;
            var state = level.getBlockState(pos);
            return level.clipWithInteractionOverride(ray.eye, end, pos, clip.getBlockShape(state, level, pos), state);
        }, ignored -> null);
    }

    interface PoseScope extends AutoCloseable {
        @Override void close();
    }

    static PoseScope enter(ServerPlayer player, ZoneInteractionFrame frame) {
        return enter(player, frame.id, frame.pose);
    }

    static PoseScope packetPose(ServerPlayer player, ZoneInteractionFrame frame, Packet<?> packet) {
        return frame.physical && ModernPlatform.custom(packet) ? null : enter(player, frame);
    }

    private record PlotPlayer(ServerPlayer player, UUID space) {}
    private static final ThreadLocal<PlotPlayer> plotPlayer=new ThreadLocal<>();

    /** Scope native calls to the verified grid ray. Nested callbacks borrow
     * the current pose. No teleport is sent to either client. */
    private static PoseScope enter(ServerPlayer player,UUID space,ZoneUse.Ray pose) {
        if (pose==null || inSpace(player,space)) return null;
        var level=player.getCommandSenderWorld();
        var saved=ZoneInteractionLook.Observer.capture(player);
        var previous=plotPlayer.get();
        var p=pose.origin();
        player.absMoveTo(p.x(),p.y(),p.z(),pose.yaw(),pose.pitch());
        ZoneInteractionLook.syncPlacementView(player);
        plotPlayer.set(new PlotPlayer(player,space));
        return () -> {
            if (previous==null) plotPlayer.remove(); else plotPlayer.set(previous);
            if (player.getCommandSenderWorld()==level) saved.restore(player);
        };
    }

    /** The native actor is already placed in grid coordinates while the
     * owner executes the loan, including continuing validity checks. */
    static boolean inSpace(Entity entity,UUID id) {
        var frame=plotPlayer.get();
        return frame!=null && frame.player==entity && frame.space.equals(id);
    }
}
