package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Result;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.items.IItemHandler;

/** One native method at the requested slot/tank. Never scan an inventory for a substitute. */
public final class NativeMethods {
    private NativeMethods() {}

    public static CapabilitySession.Access at(ServerLevel level,long position) {
        var pos=BlockPos.of(position);
        var chunk=level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
        if (chunk==null || level.isOutsideBuildHeight(pos)) return null;
        var state=chunk.getBlockState(pos);
        if (!BoxCapabilities.candidate(state) || state.getBlock() instanceof ZoneProxyBlock) return null;
        var tile=ModernPorts.provider(chunk,pos,state);
        if (tile instanceof ZoneProxyBlockEntity || tile!=null && tile.isRemoved()
            || tile==null && state.hasBlockEntity()) return null;
        return new CapabilitySession.Access() {
            private Object handler;
            @Override public Object provider() { return tile==null ? state : tile; }
            @Override public boolean blockEntity() { return tile!=null; }
            @Override public boolean current() {
                return level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4)==chunk
                    && (tile==null ? chunk.getBlockState(pos)==state : !tile.isRemoved() && chunk.getBlockEntities().get(pos)==tile);
            }
            @Override public PortGenerations.Handler handler(Query q) {
                var resolved=BoxCapabilities.resolve(level,pos,tile,q.kind(),q.face());
                handler=resolved.value();
                return resolved;
            }
            @Override public Result invoke(Query q) {
                if (handler==null) handler(q);
                return dispatch(handler,q);
            }
            @Override public long fluidBalance(Query q) {
                var tanks=(IFluidHandler)handler;
                var requested=fluid(q.identity());
                return CapabilitySession.Access.fluidBalance(q,tanks.getTanks(),i -> {
                    // Compare native tags/components before attempting to encode unrelated fluids.
                    var stored=tanks.getFluidInTank(i);
                    return stored.isFluidEqual(requested) ? fluidResult(stored) : Result.ZERO;
                });
            }
        };
    }

    public static boolean represents(Resource resource) {
        try {
            return switch (resource.kind()) {
                case ENERGY -> true;
                case ITEM -> !ItemResources.unit(resource).isEmpty();
                case FLUID -> {
                    var fluid=BoxCapabilities.fluid(resource.id(),resource.nbt(),1);
                    yield !fluid.isEmpty() && resource.sameIdentity(BoxCapabilities.resource(fluid,1));
                }
            };
        } catch (RuntimeException | LinkageError invalid) { return false; }
    }
    public static int stackLimit(Resource resource) {
        var item=ItemResources.unit(resource);
        return item.isEmpty() ? 0 : item.getMaxStackSize();
    }

    private static ItemStack item(Resource resource) {
        var stack=ItemResources.stack(resource);
        if (stack.isEmpty()) throw new IllegalArgumentException("Unrepresentable native item");
        return stack;
    }
    private static FluidStack fluid(Resource resource) {
        return BoxCapabilities.fluid(resource.id(),resource.nbt(),resource.amount());
    }
    private static Result itemResult(ItemStack value) {
        return value.isEmpty() ? Result.ZERO : Result.resource(ItemResources.capture(value));
    }
    private static Result fluidResult(FluidStack value) {
        return value.isEmpty() ? Result.ZERO : Result.resource(BoxCapabilities.resource(value,value.getAmount()));
    }

    static Result dispatch(Object nativeHandler,Query q) {
        if (nativeHandler==null) return null;
        int slot=q.slot();
        var method=q.method();
        var resource=q.resource();
        if (q.kind()==Kind.ITEM) {
            var items=(IItemHandler)nativeHandler;
            if (method==PortCall.Method.SIZE) return Result.number(items.getSlots());
            if (slot>=items.getSlots()) return Result.ZERO;
            return switch (method) {
                case LIMIT -> Result.number(items.getSlotLimit(slot));
                case READ -> itemResult(items.getStackInSlot(slot));
                case VALID -> Result.flag(items.isItemValid(slot,item(resource)));
                case INSERT, TEST_INSERT -> {
                    var left=items.insertItem(slot,item(resource),!q.writes());
                    if (!left.isEmpty() && !q.matches(ItemResources.capture(left)))
                        throw new IllegalStateException("Incompatible insertion remainder");
                    yield Result.number(q.amount()-left.getCount());
                }
                case EXTRACT, TEST_EXTRACT -> itemResult(items.extractItem(slot,q.amount(),!q.writes()));
                default -> null;
            };
        }
        if (q.kind()==Kind.FLUID) {
            var tank=(IFluidHandler)nativeHandler;
            if (!method.moves() && method!=PortCall.Method.SIZE && slot>=tank.getTanks()) return Result.ZERO;
            var action=q.writes() ? IFluidHandler.FluidAction.EXECUTE : IFluidHandler.FluidAction.SIMULATE;
            return switch (method) {
                case SIZE -> Result.number(tank.getTanks());
                case READ -> fluidResult(tank.getFluidInTank(slot));
                case LIMIT -> Result.number(tank.getTankCapacity(slot));
                case VALID -> Result.flag(tank.isFluidValid(slot,fluid(resource)));
                case INSERT, TEST_INSERT -> Result.number(tank.fill(fluid(resource),action));
                case EXTRACT, TEST_EXTRACT -> fluidResult(resource==null ? tank.drain(q.amount(),action)
                    : tank.drain(fluid(resource),action));
                default -> null;
            };
        }
        var energy=(IEnergyStorage)nativeHandler;
        return switch (method) {
            case READ -> Result.number(energy.getEnergyStored());
            case LIMIT -> Result.number(energy.getMaxEnergyStored());
            case CAN_INSERT -> Result.flag(energy.canReceive());
            case CAN_EXTRACT -> Result.flag(energy.canExtract());
            case INSERT, TEST_INSERT -> Result.number(energy.receiveEnergy(q.amount(),!q.writes()));
            case EXTRACT, TEST_EXTRACT -> Result.number(energy.extractEnergy(q.amount(),!q.writes()));
            default -> null;
        };
    }
}
