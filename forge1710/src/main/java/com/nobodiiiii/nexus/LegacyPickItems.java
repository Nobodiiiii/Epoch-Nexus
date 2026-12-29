package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.TargetItem;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.runtime.SpaceMotion.Vector;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import java.io.IOException;

final class LegacyPickItems {
    private LegacyPickItems() {}

    private static Vector point(Vec3 p) { return new Vector(p.xCoord,p.yCoord,p.zCoord); }
    private static Vec3 vector(Vector p) { return Vec3.createVectorHelper(p.x(),p.y(),p.z()); }

    private static ItemStack refused() {
        Count.BLOCK_PICK_ITEM_REFUSED.hit();
        return LegacyStacks.EMPTY;
    }

    static boolean localOwner(LegacyBox box,long key,MovingObjectPosition target) {
        if (target instanceof LegacyRays.MovingHit && ZoneCells.x(key)==target.blockX
                && ZoneCells.y(key)==target.blockY && ZoneCells.z(key)==target.blockZ)
            return box.manifest().ownsCell(key,box.special(),false,((LegacyRays.MovingHit)target).space);
        return box.owns(key);
    }

    static ItemStack block(World world,int x,int y,int z,boolean detailed,MovingObjectPosition target,EntityPlayer player) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || !LegacyTerrainAccess.valid(x,y,z) || player!=null && player.worldObj!=world) return refused();
        if (world.isRemote) {
            if (world!=server.runtime.mc.theWorld || !server.runtime.mc.func_152345_ab()
                    || !LegacyBindings.inOverworld(server.runtime.mc) || player!=null && player!=server.runtime.mc.thePlayer)
                return refused();
        } else if (world!=server.level || server.thread!=Thread.currentThread()) return refused();
        LegacyBox box=server.box;
        long position=ZoneCells.pack(x,y,z);
        if (box==null || !box.live() || box.archived() || localOwner(box,position,target) || !world.isRemote && box.nativeStorage(position))
            return refused();
        com.nobodiiiii.nexus.box.BlockBoxManifest basis=box.manifest();
        long layout=basis.layoutRevision();
        TargetItem.BlockHit hit=null;
        if (target!=null) {
            if (target.typeOfHit==MovingObjectPosition.MovingObjectType.ENTITY || target.sideHit<0 || target.sideHit>5 || target.hitVec==null
                    || !LegacyTerrainAccess.valid(target.blockX,target.blockY,target.blockZ)
                    || target instanceof LegacyRays.ProjectedHit) return refused();
            long cell=ZoneCells.pack(target.blockX,target.blockY,target.blockZ);
            hit=new TargetItem.BlockHit(cell,point(LegacyRays.blockPoint(target)),target.sideHit,false,
                target.typeOfHit==MovingObjectPosition.MovingObjectType.MISS,target.subHit,
                target instanceof LegacyRays.MovingHit ? ((LegacyRays.MovingHit)target).space : basis.boundSpace(cell));
            if (!hit.matches(basis,box.spaces.column(target.blockX,target.blockZ),false)) return refused();
        }
        TargetItem.Result result=ZoneWorld.pickItem(world,world.isRemote,layout,new TargetItem.Block(position,detailed,hit),player,
            key -> NativeBodies.motionSample(key,player),null,null);
        if (box!=server.box || layout!=box.manifest().layoutRevision()) return refused();
        return decode(world,box,result,false);
    }

    static ItemStack entity(ActorReference reference,MovingObjectPosition target) {
        Entity actor=(Entity)reference;
        LegacyBox box=LegacyHooks.box(actor.worldObj);
        if (box==null || !box.live() || target!=null && (target.entityHit!=actor || target.hitVec==null)) {
            Count.BLOCK_PICK_ITEM_REFUSED.hit();
            return null;
        }
        TargetItem.Result result=ZoneWorld.pickItem(actor.worldObj,false,box.manifest().layoutRevision(),
            null,null,null,reference,target==null ? null : point(target.hitVec));
        return decode(actor.worldObj,box,result,true);
    }

    private static ItemStack unit(PortableItem item) {
        try {
            ItemStack stack=LegacyItems.project(item);
            return !LegacyStacks.empty(stack) && item.acceptsLimit(stack.getMaxStackSize()) ? stack : null;
        } catch (IOException failed) {
            ZoneWorld.itemError(failed);
            return null;
        }
    }

    private static ItemStack decode(World world,LegacyBox box,TargetItem.Result result,boolean nullable) {
        if (result!=null) {
            if (result.unit()==null) {
                Count.BLOCK_PICK_ITEM_EMPTY.hit();
                return nullable && result.count()<0 ? null : LegacyStacks.EMPTY;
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
        return nullable ? null : LegacyStacks.EMPTY;
    }

    static TargetItem.Result answer(WorldServer world,TargetItem.Query request,Entity actor,EntityPlayer player) throws IOException {
        ItemStack stack;
        long start;
        if (actor!=null) {
            start=SyncTiming.now();
            stack=actor.getPickedResult(request.point()==null ? null : new MovingObjectPosition(actor,vector(request.point())));
        } else {
            LegacyBox box=LegacyHooks.box(world);
            long cell=request.block().position();
            int x=ZoneCells.x(cell),y=ZoneCells.y(cell),z=ZoneCells.z(cell);
            if (box==null || !box.live() || box.manifest().layoutRevision()!=request.layout()
                    || !LegacyTerrainAccess.valid(x,y,z) || !box.owns(cell) || !box.nativeStorage(cell)
                    || !box.canCall() || !box.blocks.readable(cell)) return null;
            TargetItem.BlockHit hit=request.block().hit();
            if (hit!=null && hit.space()!=null && (!hit.matches(box.manifest(),
                    box.spaces.column(ZoneCells.x(hit.cell()),ZoneCells.z(hit.cell())),false)
                    || request.block().space()!=null && !hit.space().equals(box.manifest().boundSpace(cell)))) return null;
            net.minecraft.block.Block block=SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.targetRead,SyncTiming.now(),world.getBlock(x,y,z));
            if (block==LegacyContent.PROXY) return null;
            MovingObjectPosition target=null;
            if (hit!=null) {
                target=new MovingObjectPosition(ZoneCells.x(hit.cell()),ZoneCells.y(hit.cell()),ZoneCells.z(hit.cell()),
                    hit.face(),vector(hit.at()),!hit.miss());
                target.subHit=hit.subHit();
            }
            start=SyncTiming.now();
            stack=request.block().detailed() ? block.getPickBlock(target,world,x,y,z,player) : block.getPickBlock(target,world,x,y,z);
        }
        SyncTiming.PICK_ITEM.finish(SyncTiming.Stage.nativeCall,start);
        Count.BLOCK_PICK_ITEM_EXECUTED.hit();
        if (stack==null) return TargetItem.Result.ABSENT;
        return LegacyStacks.empty(stack) ? TargetItem.Result.EMPTY : SyncTiming.PICK_ITEM.measured(SyncTiming.Stage.capture,
            SyncTiming.now(),new TargetItem.Result(LegacyItems.carried(LegacyStacks.copy(stack,1)),stack.stackSize));
    }
}
