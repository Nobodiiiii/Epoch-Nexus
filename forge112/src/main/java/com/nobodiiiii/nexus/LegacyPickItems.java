package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import java.io.IOException;

final class LegacyPickItems {
    private LegacyPickItems() {}

    private static Vector point(Vec3d p) { return new Vector(p.x,p.y,p.z); }
    private static Vec3d vector(Vector p) { return new Vec3d(p.x(),p.y(),p.z()); }

    private static ItemStack refused() {
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return ItemStack.EMPTY;
    }

    static boolean localOwner(LegacyBox box,BlockPos pos,RayTraceResult target) {
        long key=LegacyBlockAccess.address(pos);
        if (target instanceof LegacyRays.MovingHit && pos.equals(target.getBlockPos()))
            return box.manifest().ownsCell(key,box.special(),false,((LegacyRays.MovingHit)target).space);
        return box.owns(key);
    }

    static ItemStack block(World world,BlockPos pos,boolean detailed,RayTraceResult target,EntityPlayer player) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || !LegacyTerrainAccess.valid(pos) || player!=null && player.world!=world) return refused();
        if (world.isRemote) {
            if (world!=server.runtime.mc.world || !server.runtime.mc.isCallingFromMinecraftThread()
                    || !LegacyBindings.inOverworld(server.runtime.mc) || player!=null && player!=server.runtime.mc.player)
                return refused();
        } else if (world!=server.level || server.thread!=Thread.currentThread()) return refused();
        LegacyBox box=server.box;
        long position=LegacyBlockAccess.address(pos);
        if (box==null || !box.live() || box.archived() || localOwner(box,pos,target)
                || !world.isRemote && box.nativeStorage(position))
            return refused();
        BlockBoxManifest basis=box.manifest();
        long layout=basis.layoutRevision();
        TargetItem.BlockHit hit=null;
        if (target!=null) {
            if (target.typeOfHit==RayTraceResult.Type.ENTITY || target.sideHit==null || target.hitVec==null
                    || target.getBlockPos()==null || !LegacyTerrainAccess.valid(target.getBlockPos())
                    || target instanceof LegacyRays.ProjectedHit) return refused();
            BlockPos at=target.getBlockPos();
            long cell=LegacyBlockAccess.address(at);
            hit=new TargetItem.BlockHit(cell,point(LegacyRays.blockPoint(target)),
                target.sideHit.getIndex(),false,target.typeOfHit==RayTraceResult.Type.MISS,target.subHit,
                target instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)target).space : basis.boundSpace(cell));
            if (!hit.matches(basis,box.spaces.column(at.getX(),at.getZ()),false)) return refused();
        }
        TargetItem.Result result=ZoneWorld.pickItem(world,world.isRemote,layout,new TargetItem.Block(position,detailed,hit),player,
            key -> NativeBodies.motionSample(key,player),null,null);
        if (box!=server.box || layout!=box.manifest().layoutRevision()) return refused();
        return decode(world,box,result,false);
    }

    static ItemStack entity(ActorReference reference,RayTraceResult target) {
        Entity actor=(Entity)reference;
        LegacyBox box=LegacyHooks.box(actor.world);
        if (box==null || !box.live() || target!=null && (target.entityHit!=actor || target.hitVec==null)) {
            Count.BLOCK_PICK_ITEM_REFUSED.hit();
            return null;
        }
        TargetItem.Result result=ZoneWorld.pickItem(actor.world,false,box.manifest().layoutRevision(),
            null,null,null,reference,target==null ? null : point(target.hitVec));
        return decode(actor.world,box,result,true);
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
            ItemStack stack=world.isRemote ? box.pickedItems.read(result,world.getTotalWorldTime(),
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

    static TargetItem.Result answer(WorldServer world,TargetItem.Query request,Entity actor,EntityPlayer player) throws IOException {
        ItemStack stack;
        long start;
        if (actor!=null) {
            start=SyncTiming.now();
            stack=actor.getPickedResult(request.point()==null ? null : new RayTraceResult(actor,vector(request.point())));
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
            IBlockState state=SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.targetRead,SyncTiming.now(),world.getBlockState(pos));
            if (state.getBlock()==LegacyContent.PROXY) return null;
            start=SyncTiming.now();
            if (!request.block().detailed()) stack=state.getBlock().getItem(world,pos,state);
            else if (hit==null) stack=state.getBlock().getPickBlock(state,null,world,pos,player);
            else {
                RayTraceResult target=new RayTraceResult(hit.miss() ? RayTraceResult.Type.MISS : RayTraceResult.Type.BLOCK,
                    vector(hit.at()),EnumFacing.byIndex(hit.face()),LegacyBlockAccess.position(hit.cell()));
                target.subHit=hit.subHit();
                stack=state.getBlock().getPickBlock(state,target,world,pos,player);
            }
        }
        SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.nativeCall,start);
        Count.BLOCK_PICK_ITEM_EXECUTED.hit();
        if (stack==null) return TargetItem.Result.ABSENT;
        return stack.isEmpty() ? TargetItem.Result.EMPTY : SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.capture,
            SyncTiming.now(),new TargetItem.Result(LegacyItems.carried(LegacyStacks.copy(stack,1)),stack.getCount()));
    }
}
