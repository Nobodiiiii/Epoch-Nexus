package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep;
import net.minecraft.util.math.vector.Vector3d;
import net.minecraft.network.play.client.CPlayerDiggingPacket.Action;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.*;
import net.minecraft.util.math.*;
import net.minecraft.world.server.ServerWorld;
import java.util.List;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.ZoneItemUse.Outcome;
import net.minecraft.server.management.PlayerInteractionManager;
import net.minecraft.util.text.StringTextComponent;
import net.minecraft.util.text.event.HoverEvent;

final class LegacyActions {
    private LegacyActions() {}
    static boolean craftingEmpty(ServerPlayerEntity p) {
        for (int i = 1; i <= 4; i++)
            if (!LegacyStacks.empty(p.inventoryMenu.getSlot(i).getItem())) return false;
        return true;
    }
    static ItemStack item(PlayerEntity p, boolean off) { return p.getItemInHand(off ? Hand.OFF_HAND : Hand.MAIN_HAND); }
    static void message(Minecraft mc, String text) {
        mc.player.displayClientMessage(new net.minecraft.util.text.StringTextComponent(text),false);
    }
    static void summary(Minecraft mc,String title,String details) {
        mc.player.displayClientMessage(new StringTextComponent(title).withStyle(style ->
            style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,new StringTextComponent(details)))),false);
    }
    static net.minecraft.client.gui.FontRenderer font(Minecraft mc) { return mc.font; }
    static double distance(Minecraft mc, Point eye) {
        RayTraceResult result = mc.hitResult;
        return result == null || result.getType() == RayTraceResult.Type.MISS ? 7 : eye.distance(point(result.getLocation()));
    }
    static ZoneTunerSelection.RayHit trace(Minecraft mc, ZoneCameraMath.Vec3 a, ZoneCameraMath.Vec3 b) {
        LegacyPick hit = hit(mc.level.clip(new RayTraceContext(new Vector3d(a.x,a.y,a.z),new Vector3d(b.x,b.y,b.z),
            RayTraceContext.BlockMode.OUTLINE,RayTraceContext.FluidMode.NONE,mc.player)));
        if (hit == null) return null;
        BlockPos pos = new BlockPos(hit.x(),hit.y(),hit.z());
        boolean replaceable = mc.level.getBlockState(pos).getMaterial().isReplaceable();
        return new ZoneTunerSelection.RayHit(new ZoneTunerSelection.BlockPoint(hit.x(),hit.y(),hit.z()),
            ZoneCrossingSweep.Face.valueOf(hit.face.name()), replaceable);
    }
    static void swing(PlayerEntity p) { p.swing(Hand.MAIN_HAND); }
    static boolean attackHeld(Minecraft mc) { return mc.options.keyAttack.isDown(); }
    static boolean useHeld(Minecraft mc) { return mc.options.keyUse.isDown(); }
    static boolean keyDown(Object key) { return ((net.minecraft.client.settings.KeyBinding)key).isDown(); }
    static ZoneHeldUse.Keys useKeys(Minecraft mc) {
        net.minecraft.util.MovementInput input=mc.player.input;
        int keys=(input.up?1:0)|(input.down?2:0)|(input.left?4:0)|(input.right?8:0)|(input.jumping?16:0);
        return new ZoneHeldUse.Keys(keys,LegacyRemoteScreen.modifiers());
    }
    static boolean inReach(Entity entity,Point eye,double reach) {
        AxisAlignedBB b=entity.getBoundingBox().inflate(entity.getPickRadius());
        return ZoneInteractionRules.inReach(eye.x(),eye.y(),eye.z(),reach,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }
    static double reach(ServerPlayerEntity p) {
        return Math.max(0,Math.min(ZoneInteractionRules.MAX_REACH,
            p.getAttributeValue(net.minecraftforge.common.ForgeMod.REACH_DISTANCE.get())-(p.gameMode.isCreative()?0:.5)));
    }
    static boolean mayEdit(ServerWorld w, ServerPlayerEntity p, BlockPos pos) {
        return w.getWorldBorder().isWithinBounds(pos) && w.mayInteract(p,pos);
    }
    static boolean mayEdit(ServerPlayerEntity p, ServerWorld w, long pos) { return mayEdit(w,p,BlockPos.of(pos)); }
    private static Vector3d vec(Point p) { return new Vector3d(p.x(),p.y(),p.z()); }
    private static Point point(Vector3d v) { return new Point(v.x,v.y,v.z); }
    static LegacyPick client(Minecraft mc) {
        RayTraceResult result=mc.hitResult;
        return result instanceof EntityRayTraceResult ? new LegacyPick(((EntityRayTraceResult)result).getEntity(),
            point(result.getLocation())) : hit(result);
    }
    private static LegacyPick hit(RayTraceResult result) {
        if (result == null || result.getType() != RayTraceResult.Type.BLOCK) return null;
        BlockRayTraceResult block = (BlockRayTraceResult)result;
        return new LegacyPick(block.getBlockPos().asLong(),point(LegacyRays.blockPoint(block)),block.getDirection().ordinal(),
            block instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)block).space : null,
            block instanceof LegacyRays.ProjectedHit ? ((LegacyRays.ProjectedHit)block).layout : -1);
    }
    static LegacyPick clip(ServerWorld w, int x, int y, int z, Point a, Point b) {
        BlockPos at = new BlockPos(x,y,z);
        return hit(w.getBlockState(at).getShape(w,at).clip(vec(a),vec(b),at));
    }
    static List<?> nearby(ServerWorld w, Entity p, Point a, Point b) {
        return w.getEntities(p,new AxisAlignedBB(vec(a),vec(b)).inflate(1));
    }
    static Point clip(Entity e, Point a, Point b) {
        AxisAlignedBB bounds = e.getBoundingBox().inflate(e.getPickRadius());
        return bounds.contains(vec(a)) ? a : bounds.clip(vec(a),vec(b)).map(LegacyActions::point).orElse(null);
    }
    static BlockRayTraceResult ray(LegacyPick hit) {
        return new BlockRayTraceResult(vec(hit.point),Direction.values()[hit.face.ordinal()],BlockPos.of(hit.position),false);
    }
    static long placementCell(PlayerEntity p,LegacyPick hit,ItemStack stack) {
        if (!(stack.getItem() instanceof net.minecraft.item.BlockItem)) return hit.face.offset(hit.position);
        Hand hand=p.getOffhandItem()==stack ? Hand.OFF_HAND : Hand.MAIN_HAND;
        return new net.minecraft.item.BlockItemUseContext(p,hand,stack,ray(hit)).getClickedPos().asLong();
    }
    static final class ItemHook {
        static final boolean BOUND=java.util.Arrays.stream(PlayerInteractionManager.class.getDeclaredMethods())
            .anyMatch(m -> m.isAnnotationPresent(ZoneItemUse.Bound.class));
    }
    static java.util.Optional<ActionResultType> useOn(PlayerInteractionManager manager,ServerPlayerEntity player,
            net.minecraft.world.World level,ItemStack stack,Hand hand,BlockRayTraceResult result,Boolean split,LegacyHeldUse input) {
        return ZoneItemUse.dispatch(player,stack,hand,result,split!=null && split==(hand==Hand.OFF_HAND),
            ItemHook.BOUND,input,() -> manager.useItemOn(player,level,stack,hand,result));
    }
    static Outcome useHands(ServerPlayerEntity p,ServerWorld world,LegacyPick hit,boolean off,Boolean split) {
        for (Hand hand:Hand.values()) {
            if (off && hand==Hand.MAIN_HAND) continue;
            ItemStack stack=p.getItemInHand(hand);
            ActionResultType result;
            if (hit.entity!=null) {
                Vector3d offset=vec(hit.point).subtract(hit.entity.position());
                result=net.minecraftforge.common.ForgeHooks.onInteractEntityAt(p,hit.entity,offset,hand);
                if (result==null) result=hit.entity.interactAt(p,offset,hand);
                if (!result.consumesAction()) result=p.interactOn(hit.entity,hand);
            } else {
                java.util.Optional<ActionResultType> used=useOn(p.gameMode,p,world,stack,hand,ray(hit),split,null);
                if (!used.isPresent()) return !stack.isEmpty() && p.getItemInHand(hand)==stack ? Outcome.ITEM : Outcome.STOP;
                result=used.get();
                if (result==ActionResultType.FAIL) return Outcome.STOP;
            }
            if (result.shouldSwing()) p.swing(hand);
            if (result.consumesAction()) return Outcome.CONSUMED;
            if (p.containerMenu!=p.inventoryMenu || p.isUsingItem()) return Outcome.STOP;
            if (split!=null && split==(hand==Hand.OFF_HAND) && !stack.isEmpty() && stack.getItem()==LegacyContent.STORED)
                return Outcome.AIR;
            if (!stack.isEmpty() && p.gameMode.useItem(p,world,stack,hand).consumesAction()) return Outcome.CONSUMED;
        }
        return Outcome.STOP;
    }
    static Outcome air(ServerPlayerEntity p,ServerWorld world,boolean off) {
        if (p.containerMenu!=p.inventoryMenu || p.isUsingItem()) return Outcome.STOP;
        ItemStack stack=item(p,off);
        if (stack.isEmpty()) return Outcome.PASS;
        if (stack.getItem()==LegacyContent.STORED) return Outcome.STOP;
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            return p.gameMode.useItem(p,world,stack,off ? Hand.OFF_HAND : Hand.MAIN_HAND).consumesAction()
                ? Outcome.CONSUMED : Outcome.PASS;
        }
    }
    static Outcome useItemOn(ServerPlayerEntity p,ServerWorld world,LegacyPick hit,boolean off) {
        ItemStack stack=item(p,off);
        if (stack.isEmpty() || stack.getItem()==LegacyContent.STORED) return Outcome.STOP;
        Hand hand=off ? Hand.OFF_HAND : Hand.MAIN_HAND;
        try (ZoneItemUse ignored=ZoneItemUse.continuation(p)) {
            ItemStack original=stack.copy();
            int count=stack.getCount();
            boolean creative=p.gameMode.isCreative();
            ActionResultType result=stack.useOn(new net.minecraft.item.ItemUseContext(p,hand,ray(hit)));
            if (creative) stack.setCount(count);
            if (result.consumesAction()) net.minecraft.advancements.CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(p,BlockPos.of(hit.position),original);
            if (result.shouldSwing()) p.swing(hand);
            return result.consumesAction() ? Outcome.CONSUMED : result==ActionResultType.FAIL ? Outcome.STOP : Outcome.PASS;
        }
    }
    private static void dig(ServerPlayerEntity p, LegacyPick hit, Action action) {
        p.gameMode.handleBlockBreakAction(BlockPos.of(hit.position),action,Direction.values()[hit.face.ordinal()],256);
    }
    private static final LegacyMining MINING = new LegacyMining(net.minecraft.server.management.PlayerInteractionManager.class);
    static int miningStage(ServerPlayerEntity p) { return MINING.stage(p.gameMode); }
    static void mine(ServerPlayerEntity p, LegacyPick hit) {
        dig(p,hit,Action.START_DESTROY_BLOCK);
    }
    static void stopMining(ServerPlayerEntity p, LegacyPick hit, boolean abort) {
        dig(p,hit,abort ? Action.ABORT_DESTROY_BLOCK : Action.STOP_DESTROY_BLOCK);
    }
}
