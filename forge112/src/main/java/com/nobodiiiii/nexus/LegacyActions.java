package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.util.*;
import net.minecraft.util.math.*;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.event.HoverEvent;
import net.minecraft.world.WorldServer;
import java.util.List;

final class LegacyActions {
    private LegacyActions() {}
    static boolean craftingEmpty(EntityPlayerMP p) {
        for (int i = 1; i <= 4; i++)
            if (!LegacyStacks.empty(p.inventoryContainer.getSlot(i).getStack())) return false;
        return true;
    }
    static ItemStack item(EntityPlayer p, boolean off) { return p.getHeldItem(off ? EnumHand.OFF_HAND : EnumHand.MAIN_HAND); }
    static void message(Minecraft mc, String text) {
        mc.player.sendMessage(new TextComponentString(text));
    }
    static void summary(Minecraft mc,String title,String details) {
        TextComponentString line=new TextComponentString(title);
        line.getStyle().setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,new TextComponentString(details)));
        mc.player.sendMessage(line);
    }
    static net.minecraft.client.gui.FontRenderer font(Minecraft mc) { return mc.fontRenderer; }
    static double distance(Minecraft mc, Point eye) {
        RayTraceResult result = mc.objectMouseOver;
        return result == null || result.typeOfHit == RayTraceResult.Type.MISS ? 7 : eye.distance(point(result.hitVec));
    }
    static ZoneTunerSelection.RayHit trace(Minecraft mc, ZoneCameraMath.Vec3 a, ZoneCameraMath.Vec3 b) {
        LegacyPick hit = hit(mc.world.rayTraceBlocks(new Vec3d(a.x,a.y,a.z), new Vec3d(b.x,b.y,b.z)));
        if (hit == null) return null;
        BlockPos pos = new BlockPos(hit.x(),hit.y(),hit.z());
        boolean replaceable = mc.world.getBlockState(pos).getBlock().isReplaceable(mc.world,pos);
        return new ZoneTunerSelection.RayHit(new ZoneTunerSelection.BlockPoint(hit.x(),hit.y(),hit.z()),
            ZoneCrossingSweep.Face.valueOf(hit.face.name()), replaceable);
    }
    static void swing(EntityPlayer p) { p.swingArm(EnumHand.MAIN_HAND); }
    static boolean attackHeld(Minecraft mc) { return mc.gameSettings.keyBindAttack.isKeyDown(); }
    static boolean useHeld(Minecraft mc) { return mc.gameSettings.keyBindUseItem.isKeyDown(); }
    static boolean keyDown(Object key) { return ((net.minecraft.client.settings.KeyBinding)key).isKeyDown(); }
    static ZoneHeldUse.Keys useKeys(Minecraft mc) {
        net.minecraft.util.MovementInput input = mc.player.movementInput;
        int keys = (input.forwardKeyDown ? 1 : 0) | (input.backKeyDown ? 2 : 0) | (input.leftKeyDown ? 4 : 0)
            | (input.rightKeyDown ? 8 : 0) | (input.jump ? 16 : 0);
        return new ZoneHeldUse.Keys(keys, LegacyRemoteScreen.modifiers());
    }
    static double reach(EntityPlayerMP p) {
        // PlayerControllerMP subtracts half a block outside creative mode.
        return Math.max(0, Math.min(ZoneInteractionRules.MAX_REACH, p.interactionManager.getBlockReachDistance()
            - (p.interactionManager.getGameType().isCreative() ? 0 : .5)));
    }
    static boolean inReach(Entity entity, Point eye, double reach) {
        AxisAlignedBB b = entity.getEntityBoundingBox().grow(entity.getCollisionBorderSize());
        return ZoneInteractionRules.inReach(eye.x(),eye.y(),eye.z(),reach,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }
    static boolean mayEdit(EntityPlayerMP p, WorldServer w, long pos) {
        BlockPos at = new BlockPos(ZoneCells.x(pos), ZoneCells.y(pos), ZoneCells.z(pos));
        return w.getWorldBorder().contains(at) && w.isBlockModifiable(p, at);
    }
    static long placementCell(EntityPlayer player, LegacyPick hit, ItemStack stack) {
        BlockPos at = new BlockPos(hit.x(),hit.y(),hit.z());
        net.minecraft.world.World level = player.getEntityWorld();
        return stack.getItem() instanceof net.minecraft.item.ItemBlock
            && level.getBlockState(at).getBlock().isReplaceable(level, at) ? hit.position : hit.face.offset(hit.position);
    }

    private static Vec3d vec(Point p) { return new Vec3d(p.x(),p.y(),p.z()); }
    private static Point point(Vec3d v) { return new Point(v.x, v.y, v.z); }
    static LegacyPick client(Minecraft mc) {
        RayTraceResult r = mc.objectMouseOver;
        if (r != null && r.typeOfHit == RayTraceResult.Type.ENTITY && r.entityHit != null)
            return new LegacyPick(r.entityHit,point(r.hitVec));
        return hit(r);
    }
    private static LegacyPick hit(RayTraceResult r) {
        if (r == null || r.typeOfHit != RayTraceResult.Type.BLOCK || r.sideHit == null) return null;
        BlockPos b = r.getBlockPos();
        return new LegacyPick(ZoneCells.pack(b.getX(), b.getY(), b.getZ()), point(LegacyRays.blockPoint(r)), r.sideHit.ordinal(),
            r instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)r).space : null,
            r instanceof LegacyRays.ProjectedHit ? ((LegacyRays.ProjectedHit)r).layout : -1);
    }
    static LegacyPick clip(WorldServer w, int x, int y, int z, Point a, Point b) {
        BlockPos at = new BlockPos(x, y, z);
        net.minecraft.block.state.IBlockState s = w.getBlockState(at);
        if (!s.getBlock().canCollideCheck(s, false)) return null;
        return hit(s.collisionRayTrace(w, at, vec(a), vec(b)));
    }
    static List<?> nearby(WorldServer w, Entity p, Point a, Point b) {
        return w.getEntitiesWithinAABBExcludingEntity(p, new AxisAlignedBB(vec(a), vec(b)).grow(1));
    }
    static Point clip(Entity e, Point a, Point b) {
        AxisAlignedBB bounds = e.getEntityBoundingBox().grow(e.getCollisionBorderSize());
        if (bounds.contains(vec(a))) return a;
        RayTraceResult hit = bounds.calculateIntercept(vec(a), vec(b));
        return hit == null ? null : point(hit.hitVec);
    }
    static final class ItemHook {
        static final boolean BOUND = java.util.Arrays.stream(net.minecraft.server.management.PlayerInteractionManager.class.getDeclaredMethods())
            .anyMatch(m -> m.isAnnotationPresent(ZoneItemUse.Bound.class));
    }

    static java.util.Optional<EnumActionResult> useOn(net.minecraft.server.management.PlayerInteractionManager manager,
            EntityPlayer p, net.minecraft.world.World w, ItemStack stack, EnumHand hand, BlockPos pos, EnumFacing face,
            float x, float y, float z, Boolean split, LegacyHeldUse input) {
        return ZoneItemUse.dispatch(p,stack,hand,pos,split!=null && split==(hand==EnumHand.OFF_HAND),ItemHook.BOUND,input,
            () -> manager.processRightClickBlock(p,w,stack,hand,pos,face,x,y,z));
    }

    static ZoneItemUse.Outcome useHands(EntityPlayerMP p, WorldServer w, LegacyPick hit, boolean off,Boolean split) {
        for (EnumHand hand : EnumHand.values()) {
            if (off && hand==EnumHand.MAIN_HAND) continue;
            ItemStack stack = p.getHeldItem(hand);
            EnumActionResult result;
            if (hit.entity != null) {
                Vec3d offset = vec(hit.point).subtract(hit.entity.getPositionVector());
                result = net.minecraftforge.common.ForgeHooks.onInteractEntityAt(p, hit.entity, offset, hand);
                if (result == null) result = hit.entity.applyPlayerInteraction(p, offset, hand);
                if (result != EnumActionResult.SUCCESS) result = p.interactOn(hit.entity, hand);
            } else {
                BlockPos pos = new BlockPos(hit.x(),hit.y(),hit.z());
                EnumFacing face = EnumFacing.values()[hit.face.ordinal()];
                java.util.Optional<EnumActionResult> used = useOn(p.interactionManager,p,w,stack,hand,pos,face,
                    hit.u(),hit.v(),hit.w(),split,null);
                if (!used.isPresent()) return !stack.isEmpty() && p.getHeldItem(hand)==stack
                    ? ZoneItemUse.Outcome.ITEM : ZoneItemUse.Outcome.STOP;
                result=used.get();
                // 1.12 rightClickMouse falls through to processRightClick on every non-success.
                if (result == EnumActionResult.SUCCESS) p.swingArm(hand);
            }
            if (result == EnumActionResult.SUCCESS) return ZoneItemUse.Outcome.CONSUMED;
            if (p.openContainer != p.inventoryContainer || p.isHandActive()) return ZoneItemUse.Outcome.STOP;
            if (split!=null && split==(hand==EnumHand.OFF_HAND) && !stack.isEmpty()
                    && stack.getItem()==LegacyContent.STORED) return ZoneItemUse.Outcome.AIR;
            if (!stack.isEmpty() && p.interactionManager.processRightClick(p,w,stack,hand)==EnumActionResult.SUCCESS)
                return ZoneItemUse.Outcome.CONSUMED;
        }
        return ZoneItemUse.Outcome.STOP;
    }

    static ZoneItemUse.Outcome air(EntityPlayerMP p,WorldServer w,boolean off) {
        if (p.openContainer!=p.inventoryContainer || p.isHandActive()) return ZoneItemUse.Outcome.STOP;
        EnumHand hand=off ? EnumHand.OFF_HAND : EnumHand.MAIN_HAND;
        ItemStack stack=p.getHeldItem(hand);
        if (stack.isEmpty()) return ZoneItemUse.Outcome.PASS;
        if (stack.getItem()==LegacyContent.STORED) return ZoneItemUse.Outcome.STOP;
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            return p.interactionManager.processRightClick(p,w,stack,hand)==EnumActionResult.SUCCESS
                ? ZoneItemUse.Outcome.CONSUMED : ZoneItemUse.Outcome.PASS;
        }
    }

    static ZoneItemUse.Outcome useItemOn(EntityPlayerMP p, WorldServer w, LegacyPick hit, boolean off) {
        EnumHand hand = off ? EnumHand.OFF_HAND : EnumHand.MAIN_HAND;
        ItemStack stack = p.getHeldItem(hand);
        if (stack.isEmpty() || stack.getItem()==LegacyContent.STORED) return ZoneItemUse.Outcome.STOP;
        // Continue only after the manager reached onItemUse. Do not replay
        // RightClickBlock, onItemUseFirst or the support's activation.
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            return finishItem(p,w,hit,hand,stack) ? ZoneItemUse.Outcome.CONSUMED : ZoneItemUse.Outcome.PASS;
        }
    }

    private static boolean finishItem(EntityPlayerMP p, WorldServer w, LegacyPick hit, EnumHand hand, ItemStack stack) {
        boolean creative = p.interactionManager.isCreative();
        int count=stack.getCount(), damage=stack.getMetadata();
        ItemStack original=creative ? null : stack.copy();
        EnumActionResult result=stack.onItemUse(p,w,new BlockPos(hit.x(),hit.y(),hit.z()),hand,
            EnumFacing.values()[hit.face.ordinal()],hit.u(),hit.v(),hit.w());
        if (creative) {
            stack.setItemDamage(damage);
            stack.setCount(count);
        } else if (stack.isEmpty()) net.minecraftforge.event.ForgeEventFactory.onPlayerDestroyItem(p,original,hand);
        if (result == EnumActionResult.SUCCESS) p.swingArm(hand);
        return result == EnumActionResult.SUCCESS;
    }
    private static final LegacyMining MINING = new LegacyMining(net.minecraft.server.management.PlayerInteractionManager.class);
    static int miningStage(EntityPlayerMP p) { return MINING.stage(p.interactionManager); }
    static void mine(EntityPlayerMP p, LegacyPick hit) {
        p.interactionManager.onBlockClicked(new BlockPos(hit.x(), hit.y(), hit.z()), EnumFacing.values()[hit.face.ordinal()]);
    }
    static void stopMining(EntityPlayerMP p, LegacyPick hit, boolean abort) {
        if (abort) p.interactionManager.cancelDestroyingBlock();
        else p.interactionManager.blockRemoving(new BlockPos(hit.x(),hit.y(),hit.z()));
    }
}
