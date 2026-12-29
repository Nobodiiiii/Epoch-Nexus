package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Public block and entity queries. Inventory selection stays with the caller. */
public final class ModernPick {
    private ModernPick() {}

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    public @interface Bound {}

    private static Vector point(Vec3 p) { return new Vector(p.x,p.y,p.z); }
    private static Vec3 vector(Vector p) { return new Vec3(p.x(),p.y(),p.z()); }

    private static ItemStack refused() {
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return ItemStack.EMPTY;
    }

    private static boolean localOwner(BlockBoxWorldStore.Session box,Level level,BlockPos pos,HitResult target) {
        if (target instanceof BlockHitResult block && pos.equals(block.getBlockPos())) {
            var space=MovingPlots.hitSpace(block);
            if (space!=null) return box.owns(pos,space);
        }
        return box.owns(level,pos);
    }

    /** A state query may see a mapped material, including in a moving grid.
     * An arbitrary caller-supplied state at the same position is not that view. */
    public static ItemStack mapped(BlockState state,HitResult hit,BlockGetter access,BlockPos pos,Player player) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.PICK_ITEM.entered();
        if (state.getBlock() instanceof ZoneProxyBlock || !(access instanceof Level level)
                || !BlockBoxWorldStore.hasSessions() || state.isAir()) return null;
        var box=ModernTerrain.session(level);
        if (box==null || !box.live() || localOwner(box,level,pos,hit) || !level.isClientSide && box.nativeStorage(pos)
                || ModernTerrain.block(level,pos)!=state) return null;
        return block(level,pos,true,hit,player);
    }

    public static ItemStack block(BlockGetter access,BlockPos pos,boolean detailed,HitResult target,Player player) {
        if (!(access instanceof Level level)) return refused();
        var box=ModernTerrain.session(level);
        if (box==null || !box.live() || box.archived() || localOwner(box,level,pos,target)
                || !level.isClientSide && box.nativeStorage(pos)
                || level.isClientSide && player!=null && player!=Minecraft.getInstance().player
                || player!=null && player.getCommandSenderWorld()!=level) return refused();
        var basis=box.manifest();
        TargetItem.BlockHit hit=null;
        if (target!=null) {
            if (!(target instanceof BlockHitResult block) || block instanceof ModernTerrain.ProjectedHit) return refused();
            var local=MovingPlots.localHit(block);
            var space=MovingPlots.hitSpace(block);
            var at=local.getBlockPos();
            if (space==null) space=basis.boundSpace(at.asLong());
            var column=box.spatialHost() ? MovingPlots.id(level,new ChunkPos(at))
                : box.materialColumn(at.getX()>>4,at.getZ()>>4);
            if (space==null && box.spatialHost()) space=column;
            hit=new TargetItem.BlockHit(at.asLong(),point(local.getLocation()),local.getDirection().ordinal(),
                local.isInside(),local.getType()==HitResult.Type.MISS,-1,space);
            if (!hit.matches(basis,column,box.spatialHost())) return refused();
        }
        var result=ZoneWorld.pickItem(level,level.isClientSide,basis.layoutRevision(),new TargetItem.Block(pos.asLong(),detailed,hit),player,
            key -> NativeBodies.motionSample(key,player),null,null);
        if (box.manifest().layoutRevision()!=basis.layoutRevision()) return refused();
        return decode(level,box,result,false);
    }

    static ItemStack entity(ActorReference reference,HitResult target) {
        var actor=(Entity)reference;
        var level=actor.getCommandSenderWorld();
        var box=ModernTerrain.session(level);
        if (box==null || !box.live() || target!=null && (!(target instanceof EntityHitResult hit) || hit.getEntity()!=actor)) {
            Count.BLOCK_PICK_ITEM_REFUSED.hit();
            return null;
        }
        var result=ZoneWorld.pickItem(level,false,box.manifest().layoutRevision(),null,null,null,reference,
            target==null ? null : point(target.getLocation()));
        return decode(level,box,result,true);
    }

    private static ItemStack decode(Level level,BlockBoxWorldStore.Session box,TargetItem.Result result,boolean nullable) {
        if (result!=null) {
            if (result.unit()==null) {
                Count.BLOCK_PICK_ITEM_EMPTY.hit();
                return nullable && result.count()<0 ? null : ItemStack.EMPTY;
            }
            long start=SyncTiming.now();
            ItemStack stack=level.isClientSide ? box.proxySync().pickedItems.read(result,level.getGameTime(),
                unit -> {
                    var decoded=ModernItems.materialize(unit,1);
                    return decoded.isEmpty() ? null : decoded;
                }, (prototype,count) -> {
                    var copy=prototype.copy();
                    copy.setCount(count);
                    return copy;
                }) : ModernItems.materialize(result.unit(),result.count());
            SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.materialize,start);
            if (stack!=null && !stack.isEmpty()) {
                Count.BLOCK_PICK_ITEM_STACK.hit();
                return stack;
            }
            Count.BLOCK_PICK_ITEM_ERROR.hit();
        }
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return nullable ? null : ItemStack.EMPTY;
    }

    static TargetItem.Result answer(ServerLevel level,TargetItem.Query request,Entity entity,Player player) {
        ItemStack stack;
        long start;
        if (entity!=null) {
            start=SyncTiming.now();
            stack=entity.getPickedResult(request.point()==null ? null : new EntityHitResult(entity,vector(request.point())));
        } else {
            var pos=BlockPos.of(request.block().position());
            var box=ModernTerrain.session(level);
            if (box==null || box.manifest().layoutRevision()!=request.layout() || box.readableBlocks()==null
                    || !box.readableBlocks().readablePick(pos,request.block())) return null;
            var hit=request.block().hit();
            var state=SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.targetRead,SyncTiming.now(),level.getBlockState(pos));
            if (state.getBlock() instanceof ZoneProxyBlock) return null;
            start=SyncTiming.now();
            if (!request.block().detailed()) stack=state.getBlock().getCloneItemStack(level,pos,state);
            else if (hit==null) stack=state.getCloneItemStack(null,level,pos,player);
            else {
                var face=Direction.values()[hit.face()];
                var at=BlockPos.of(hit.cell());
                var target=hit.miss() ? BlockHitResult.miss(vector(hit.at()),face,at)
                    : new BlockHitResult(vector(hit.at()),face,at,hit.inside());
                stack=state.getCloneItemStack(target,level,pos,player);
            }
        }
        SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.nativeCall,start);
        Count.BLOCK_PICK_ITEM_EXECUTED.hit();
        if (stack==null) return TargetItem.Result.ABSENT;
        return stack.isEmpty() ? TargetItem.Result.EMPTY : SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.capture,
            SyncTiming.now(),new TargetItem.Result(ModernItems.unit(stack),stack.getCount()));
    }
}
