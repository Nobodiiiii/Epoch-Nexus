package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.core.Direction;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import java.util.ArrayList;
import net.neoforged.neoforge.fluids.FluidStack;
import net.minecraft.core.registries.BuiltInRegistries;

final class BoxCapabilities {
    private BoxCapabilities() {}
    static boolean candidate(net.minecraft.world.level.block.state.BlockState state) {
        return state.hasBlockEntity() || ProxyBindings.registered.contains(state.getBlock());
    }

    static PortGenerations.Handler resolve(ServerLevel level, BlockPos pos, BlockEntity tile, Kind kind, int face) {
        return new PortGenerations.Handler(handler(level,pos,tile,kind,face));
    }

    static Object handler(ServerLevel level, BlockPos pos, BlockEntity tile, Kind kind, int face) {
        if (level == null || tile != null && tile.isRemoved() || tile instanceof ZoneProxyBlockEntity) return null;
        Direction side = face < 0 ? null : Direction.from3DDataValue(face);
        var state = tile == null ? level.getBlockState(pos) : tile.getBlockState();
        if (state.getBlock() instanceof ZoneProxyBlock || state.hasBlockEntity() && tile == null) return null;
        return switch (kind) {
            case ITEM -> level.getCapability(Capabilities.ItemHandler.BLOCK, pos, state, tile, side);
            case FLUID -> level.getCapability(Capabilities.FluidHandler.BLOCK, pos, state, tile, side);
            case ENERGY -> level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, state, tile, side);
        };
    }

    static BoxWire.Stock inspect(ServerLevel level, BlockPos pos, BlockEntity tile, BoxWire.Stock query) {
        try {
            Object storage = handler(level, pos, tile, query.kind(), query.face());
            return answer(query, storage);
        } catch (RuntimeException unavailable) {
            return answer(query, null);
        }
    }

    static BoxWire.Stock answer(BoxWire.Stock query, Object storage) {
        var samples = new ArrayList<Resource>();
        if (storage instanceof IItemHandler inventory && query.kind() == Kind.ITEM) {
            int limit = Math.min(256, inventory.getSlots());
            for (int i = 0; i < limit && samples.size() < BoxWire.Stock.SLOTS; i++) {
                var item = inventory.getStackInSlot(i);
                if (item.isEmpty()) continue;
                BoxWire.Stock.addItem(samples, ItemResources.capture(item));
            }
        } else if (storage instanceof IFluidHandler tank && query.kind() == Kind.FLUID) {
            for (int i = 0; i < Math.min(16, tank.getTanks()); i++) {
                var fluid = tank.getFluidInTank(i);
                if (!fluid.isEmpty()) { samples.add(resource(fluid, fluid.getAmount())); break; }
            }
        } else if (storage instanceof IEnergyStorage energy && query.kind() == Kind.ENERGY) {
            int stored = energy.getEnergyStored();
            if (stored > 0) samples.add(Resource.energy(stored));
        }
        return new BoxWire.Stock(query.id(), query.position(), query.kind(), query.face(), true, storage != null, samples);
    }

    static Resource resource(FluidStack stack, int amount) {
        if (!stack.isComponentsPatchEmpty()) throw new IllegalArgumentException("无法无损转运带组件的流体");
        return new Resource(Kind.FLUID, BuiltInRegistries.FLUID.getKey(stack.getFluid()).toString(), amount, "");
    }

    static FluidStack fluid(String id, String nbt, long amount) {
        var key = ResourceLocation.tryParse(id);
        if (amount <= 0 || !nbt.isEmpty() || key == null || !BuiltInRegistries.FLUID.containsKey(key)) return FluidStack.EMPTY;
        return new FluidStack(BuiltInRegistries.FLUID.get(key), Math.toIntExact(amount));
    }
}
