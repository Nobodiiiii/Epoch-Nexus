package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Direction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.*;
import net.minecraft.util.math.vector.Vector3d;
import net.minecraft.world.World;
import net.minecraft.world.server.ServerWorld;
import java.io.IOException;

final class LegacyPickItems {
    private LegacyPickItems() {}

    private static Vector point(Vector3d p) { return new Vector(p.x,p.y,p.z); }
    private static Vector3d vector(Vector p) { return new Vector3d(p.x(),p.y(),p.z()); }

    private static ItemStack refused() {
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return ItemStack.EMPTY;
    }

    static boolean localOwner(LegacyBox box,BlockPos pos,BlockRayTraceResult target) {
        long key=LegacyBlockAccess.address(pos);
        if (target instanceof LegacyRays.MovingHit && pos.equals(target.getBlockPos()))
            return box.manifest().ownsCell(key,box.special(),false,((LegacyRays.MovingHit)target).space);
        return box.owns(key);
    }

    static ItemStack block(net.minecraft.world.IBlockReader access,BlockPos pos,boolean detailed,RayTraceResult hitResult,PlayerEntity player) {
        if (!(access instanceof World) || hitResult!=null && !(hitResult instanceof BlockRayTraceResult)) return refused();
        World world=(World)access;
        BlockRayTraceResult target=(BlockRayTraceResult)hitResult;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || !LegacyTerrainAccess.valid(pos) || player!=null && player.level!=world) return refused();
        if (world.isClientSide) {
            if (world!=server.runtime.mc.level || !server.runtime.mc.isSameThread()
                    || !LegacyBindings.inOverworld(server.runtime.mc) || player!=null && player!=server.runtime.mc.player)
                return refused();
        } else if (world!=server.level || server.thread!=Thread.currentThread()) return refused();
        LegacyBox box=server.box;
        long position=LegacyBlockAccess.address(pos);
        if (box==null || !box.live() || box.archived() || localOwner(box,pos,target) || !world.isClientSide && box.nativeStorage(position))
            return refused();
        BlockBoxManifest basis=box.manifest();
        long layout=basis.layoutRevision();
        TargetItem.BlockHit hit=null;
        if (target!=null) {
            if (target.getType()==RayTraceResult.Type.ENTITY || target.getDirection()==null || target.getLocation()==null
                    || target.getBlockPos()==null || !LegacyTerrainAccess.valid(target.getBlockPos())
                    || target instanceof LegacyRays.ProjectedHit) return refused();
            BlockPos at=target.getBlockPos();
            long cell=LegacyBlockAccess.address(at);
            hit=new TargetItem.BlockHit(cell,point(LegacyRays.blockPoint(target)),
                target.getDirection().ordinal(),target.isInside(),target.getType()==RayTraceResult.Type.MISS,target.subHit,
                target instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)target).space : basis.boundSpace(cell));
            if (!hit.matches(basis,box.spaces.column(at.getX(),at.getZ()),false)) return refused();
        }
        TargetItem.Result result=ZoneWorld.pickItem(world,world.isClientSide,layout,new TargetItem.Block(position,detailed,hit),player,
            key -> NativeBodies.motionSample(key,player),null,null);
        if (box!=server.box || layout!=box.manifest().layoutRevision()) return refused();
        return decode(world,box,result,false);
    }

    static ItemStack entity(ActorReference reference,RayTraceResult target) {
        Entity actor=(Entity)reference;
        LegacyBox box=LegacyHooks.box(actor.level);
        if (box==null || !box.live() || target!=null && (!(target instanceof EntityRayTraceResult) || ((EntityRayTraceResult)target).getEntity()!=actor || target.getLocation()==null)) {
            Count.BLOCK_PICK_ITEM_REFUSED.hit();
            return null;
        }
        TargetItem.Result result=ZoneWorld.pickItem(actor.level,false,box.manifest().layoutRevision(),
            null,null,null,reference,target==null ? null : point(target.getLocation()));
        return decode(actor.level,box,result,true);
    }

    private static ItemStack unit(PortableItem item) {
        try {
            ItemStack stack=LegacyItems.project(item);
            return !stack.isEmpty() && item.acceptsLimit(stack.getMaxStackSize()) ? stack : null;
        } catch (IOException failed) {
            ZoneWorld.itemError(failed);
            return null;
        }
    }

    private static ItemStack decode(World world,LegacyBox box,TargetItem.Result result,boolean nullable) {
        if (result!=null) {
            if (result.unit()==null) {
                Count.BLOCK_PICK_ITEM_EMPTY.hit();
                return nullable && result.count()<0 ? null : ItemStack.EMPTY;
            }
            long start=SyncTiming.now();
            ItemStack stack=world.isClientSide ? box.pickedItems.read(result,world.getGameTime(),
                LegacyPickItems::unit,LegacyStacks::copy) : LegacyStacks.copy(unit(result.unit()),result.count());
            SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.materialize,start);
            if (!LegacyStacks.empty(stack)) {
                Count.BLOCK_PICK_ITEM_STACK.hit();
                return stack;
            }
            Count.BLOCK_PICK_ITEM_ERROR.hit();
        }
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return nullable ? null : ItemStack.EMPTY;
    }

    static TargetItem.Result answer(ServerWorld world,TargetItem.Query request,Entity actor,PlayerEntity player) throws IOException {
        ItemStack stack;
        long start;
        if (actor!=null) {
            start=SyncTiming.now();
            stack=actor.getPickedResult(request.point()==null ? null : new EntityRayTraceResult(actor,vector(request.point())));
        } else {
            LegacyBox box=LegacyHooks.box(world);
            long cell=request.block().position();
            BlockPos pos=LegacyBlockAccess.position(cell);
            if (box==null || !box.live() || box.manifest().layoutRevision()!=request.layout()
                    || !LegacyTerrainAccess.valid(pos) || !box.owns(cell) || !box.nativeStorage(cell)
                    || !box.canCall() || !box.blocks.readable(pos)) return null;
            TargetItem.BlockHit hit=request.block().hit();
            if (hit!=null && hit.space()!=null) {
                BlockPos at=LegacyBlockAccess.position(hit.cell());
                if (!hit.matches(box.manifest(),box.spaces.column(at.getX(),at.getZ()),false)
                        || request.block().space()!=null && !hit.space().equals(box.manifest().boundSpace(cell))) return null;
            }
            BlockState state=SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.targetRead,SyncTiming.now(),world.getBlockState(pos));
            if (state.getBlock()==LegacyContent.PROXY) return null;
            start=SyncTiming.now();
            if (!request.block().detailed()) stack=state.getBlock().getCloneItemStack(world,pos,state);
            else if (hit==null) stack=state.getPickBlock(null,world,pos,player);
            else {
                BlockPos at=LegacyBlockAccess.position(hit.cell());
                Direction face=Direction.from3DDataValue(hit.face());
                BlockRayTraceResult target=hit.miss() ? BlockRayTraceResult.miss(vector(hit.at()),face,at)
                    : new BlockRayTraceResult(vector(hit.at()),face,at,hit.inside());
                target.subHit=hit.subHit();
                stack=state.getPickBlock(target,world,pos,player);
            }
        }
        SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.nativeCall,start);
        Count.BLOCK_PICK_ITEM_EXECUTED.hit();
        if (stack==null) return TargetItem.Result.ABSENT;
        return stack.isEmpty() ? TargetItem.Result.EMPTY : SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.capture,
            SyncTiming.now(),new TargetItem.Result(LegacyItems.carried(LegacyStacks.copy(stack,1)),stack.getCount()));
    }
}
