package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.*;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import java.util.List;

final class LegacyActions {
    private LegacyActions() {}
    static boolean craftingEmpty(EntityPlayerMP p) {
        for (int i = 1; i <= 4; i++)
            if (!LegacyStacks.empty(p.inventoryContainer.getSlot(i).getStack())) return false;
        return true;
    }
    static ItemStack item(EntityPlayer p, boolean off) { return off ? null : p.getHeldItem(); }
    static void message(Minecraft mc, String text) {
        mc.thePlayer.addChatMessage(new ChatComponentText(text));
    }
    static void summary(Minecraft mc,String title,String details) {
        ChatComponentText line=new ChatComponentText(title);
        line.getChatStyle().setChatHoverEvent(new net.minecraft.event.HoverEvent(
            net.minecraft.event.HoverEvent.Action.SHOW_TEXT,new ChatComponentText(details)));
        mc.thePlayer.addChatMessage(line);
    }
    static net.minecraft.client.gui.FontRenderer font(Minecraft mc) { return mc.fontRenderer; }
    static double distance(Minecraft mc, Point eye) {
        MovingObjectPosition result = mc.objectMouseOver;
        return result == null || result.typeOfHit == MovingObjectPosition.MovingObjectType.MISS ? 7 : eye.distance(point(result.hitVec));
    }
    static ZoneTunerSelection.RayHit trace(Minecraft mc, ZoneCameraMath.Vec3 a, ZoneCameraMath.Vec3 b) {
        LegacyPick hit = hit(mc.theWorld.rayTraceBlocks(Vec3.createVectorHelper(a.x,a.y,a.z), Vec3.createVectorHelper(b.x,b.y,b.z)));
        if (hit == null) return null;
        boolean replaceable = mc.theWorld.getBlock(hit.x(),hit.y(),hit.z()).isReplaceable(mc.theWorld,hit.x(),hit.y(),hit.z());
        return new ZoneTunerSelection.RayHit(new ZoneTunerSelection.BlockPoint(hit.x(),hit.y(),hit.z()),
            ZoneCrossingSweep.Face.valueOf(hit.face.name()), replaceable);
    }
    static void swing(EntityPlayer p) { p.swingItem(); }
    static boolean attackHeld(Minecraft mc) { return mc.gameSettings.keyBindAttack.getIsKeyPressed(); }
    static boolean useHeld(Minecraft mc) { return mc.gameSettings.keyBindUseItem.getIsKeyPressed(); }
    static boolean keyDown(Object key) { return ((net.minecraft.client.settings.KeyBinding)key).getIsKeyPressed(); }
    static ZoneHeldUse.Keys useKeys(Minecraft mc) {
        MovementInput input = mc.thePlayer.movementInput;
        int keys = (input.moveForward > 0 ? 1 : 0) | (input.moveForward < 0 ? 2 : 0)
            | (input.moveStrafe > 0 ? 4 : 0) | (input.moveStrafe < 0 ? 8 : 0) | (input.jump ? 16 : 0);
        return new ZoneHeldUse.Keys(keys, LegacyRemoteScreen.modifiers());
    }
    static double reach(EntityPlayerMP p) {
        return Math.max(0, Math.min(ZoneInteractionRules.MAX_REACH, p.theItemInWorldManager.getBlockReachDistance()
            - (p.theItemInWorldManager.isCreative() ? 0 : .5)));
    }
    static boolean inReach(Entity entity, Point eye, double reach) {
        float border = entity.getCollisionBorderSize();
        AxisAlignedBB b = entity.boundingBox.expand(border, border, border);
        return ZoneInteractionRules.inReach(eye.x(),eye.y(),eye.z(),reach,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }
    static boolean mayEdit(EntityPlayerMP p, WorldServer w, long pos) {
        return w.canMineBlock(p, ZoneCells.x(pos), ZoneCells.y(pos), ZoneCells.z(pos));
    }
    static long placementCell(EntityPlayer player, LegacyPick hit, ItemStack stack) {
        World level = player.worldObj;
        return stack.getItem() instanceof ItemBlock
            && level.getBlock(hit.x(), hit.y(), hit.z()).isReplaceable(level, hit.x(), hit.y(), hit.z())
            ? hit.position : hit.face.offset(hit.position);
    }

    private static Vec3 vec(Point p) { return Vec3.createVectorHelper(p.x(),p.y(),p.z()); }
    private static Point point(Vec3 v) { return new Point(v.xCoord, v.yCoord, v.zCoord); }
    static LegacyPick client(Minecraft mc) {
        MovingObjectPosition r = mc.objectMouseOver;
        if (r != null && r.typeOfHit == MovingObjectPosition.MovingObjectType.ENTITY && r.entityHit != null)
            return new LegacyPick(r.entityHit, point(r.hitVec));
        return hit(r);
    }
    private static LegacyPick hit(MovingObjectPosition r) {
        if (r == null || r.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK || r.sideHit < 0 || r.sideHit >= 6) return null;
        return new LegacyPick(ZoneCells.pack(r.blockX, r.blockY, r.blockZ), point(LegacyRays.blockPoint(r)), r.sideHit,
            r instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)r).space : null,
            r instanceof LegacyRays.ProjectedHit ? ((LegacyRays.ProjectedHit)r).layout : -1);
    }
    static LegacyPick clip(WorldServer w, int x, int y, int z, Point a, Point b) {
        Block block = w.getBlock(x,y,z);
        if (!block.canCollideCheck(w.getBlockMetadata(x,y,z), false)) return null;
        return hit(block.collisionRayTrace(w, x,y,z, vec(a), vec(b)));
    }
    static List<?> nearby(WorldServer w, Entity p, Point a, Point b) {
        return w.getEntitiesWithinAABBExcludingEntity(p, AxisAlignedBB.getBoundingBox(
            Math.min(a.x(),b.x())-1, Math.min(a.y(),b.y())-1, Math.min(a.z(),b.z())-1,
            Math.max(a.x(),b.x())+1, Math.max(a.y(),b.y())+1, Math.max(a.z(),b.z())+1));
    }
    static Point clip(Entity e, Point a, Point b) {
        float border = e.getCollisionBorderSize();
        AxisAlignedBB bounds = e.boundingBox.expand(border,border,border);
        if (bounds.isVecInside(vec(a))) return a;
        MovingObjectPosition hit = bounds.calculateIntercept(vec(a), vec(b));
        return hit == null ? null : point(hit.hitVec);
    }
    static final class ItemHook {
        static final boolean BOUND = java.util.Arrays.stream(net.minecraft.server.management.ItemInWorldManager.class.getDeclaredMethods())
            .anyMatch(m -> m.isAnnotationPresent(ZoneItemUse.Bound.class));
    }

    static java.util.Optional<Boolean> useOn(net.minecraft.server.management.ItemInWorldManager manager,
            EntityPlayer p, World w, ItemStack stack, int x,int y,int z,int side,float u,float v,float h,
            boolean split, LegacyHeldUse input) {
        return ZoneItemUse.dispatch(p,stack,LegacyHeldUse.Hand.MAIN,null,split,ItemHook.BOUND,input,
            () -> manager.activateBlockOrUseItem(p,w,stack,x,y,z,side,u,v,h));
    }

    static ZoneItemUse.Outcome useHands(EntityPlayerMP p, WorldServer w, LegacyPick hit,boolean off,Boolean split) {
        if (off) return ZoneItemUse.Outcome.STOP;
        ItemStack stack=p.getHeldItem();
        boolean result;
        if (hit.entity!=null) result=p.interactWith(hit.entity);
        else {
            java.util.Optional<Boolean> used=useOn(p.theItemInWorldManager,p,w,stack,hit.x(),hit.y(),hit.z(),
                hit.face.ordinal(),hit.u(),hit.v(),hit.w(),Boolean.FALSE.equals(split),null);
            if (!used.isPresent()) return !LegacyStacks.empty(stack) && p.getHeldItem()==stack
                ? ZoneItemUse.Outcome.ITEM : ZoneItemUse.Outcome.STOP;
            result=used.get();
            if (result) p.swingItem();
        }
        if (result) return ZoneItemUse.Outcome.CONSUMED;
        if (p.openContainer!=p.inventoryContainer || p.isUsingItem()) return ZoneItemUse.Outcome.STOP;
        if (Boolean.FALSE.equals(split) && !LegacyStacks.empty(stack) && stack.getItem()==LegacyContent.STORED)
            return ZoneItemUse.Outcome.AIR;
        return !LegacyStacks.empty(stack) && p.theItemInWorldManager.tryUseItem(p,w,stack)
            ? ZoneItemUse.Outcome.CONSUMED : ZoneItemUse.Outcome.STOP;
    }

    static ZoneItemUse.Outcome air(EntityPlayerMP p,WorldServer w,boolean off) {
        if (off || p.openContainer!=p.inventoryContainer || p.isUsingItem()) return ZoneItemUse.Outcome.STOP;
        ItemStack stack=p.getHeldItem();
        if (LegacyStacks.empty(stack)) return ZoneItemUse.Outcome.PASS;
        if (stack.getItem()==LegacyContent.STORED) return ZoneItemUse.Outcome.STOP;
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            return p.theItemInWorldManager.tryUseItem(p,w,stack) ? ZoneItemUse.Outcome.CONSUMED : ZoneItemUse.Outcome.PASS;
        }
    }

    static ZoneItemUse.Outcome useItemOn(EntityPlayerMP p, WorldServer w, LegacyPick hit, boolean off) {
        ItemStack stack=p.getHeldItem();
        if (off || LegacyStacks.empty(stack) || stack.getItem()==LegacyContent.STORED) return ZoneItemUse.Outcome.STOP;
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            int count=stack.stackSize, damage=stack.getItemDamage();
            boolean result=stack.tryPlaceItemIntoWorld(p,w,hit.x(),hit.y(),hit.z(),
                hit.face.ordinal(),hit.u(),hit.v(),hit.w());
            if (p.theItemInWorldManager.isCreative()) {
                stack.setItemDamage(damage);
                stack.stackSize=count;
            }
            if (stack.stackSize<=0) net.minecraftforge.event.ForgeEventFactory.onPlayerDestroyItem(p,stack);
            if (result) p.swingItem();
            return result ? ZoneItemUse.Outcome.CONSUMED : ZoneItemUse.Outcome.PASS;
        }
    }
    private static final LegacyMining MINING = new LegacyMining(net.minecraft.server.management.ItemInWorldManager.class);
    static int miningStage(EntityPlayerMP p) { return MINING.stage(p.theItemInWorldManager); }
    static void mine(EntityPlayerMP p, LegacyPick hit) {
        p.theItemInWorldManager.onBlockClicked(hit.x(),hit.y(),hit.z(),hit.face.ordinal());
    }
    static void stopMining(EntityPlayerMP p, LegacyPick hit, boolean abort) {
        if (abort) p.theItemInWorldManager.cancelDestroyingBlock(hit.x(),hit.y(),hit.z());
        else p.theItemInWorldManager.uncheckedTryHarvestBlock(hit.x(),hit.y(),hit.z());
    }
}
