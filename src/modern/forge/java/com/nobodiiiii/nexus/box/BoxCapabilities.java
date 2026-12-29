package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.capability.IFluidHandler;
import java.util.ArrayList;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.common.util.LazyOptional;

final class BoxCapabilities {
    private BoxCapabilities() {}
    static boolean candidate(net.minecraft.world.level.block.state.BlockState state) { return state.hasBlockEntity(); }

    static Object handler(BlockEntity tile, Kind kind, int face) {
        return handler(null, null, tile, kind, face);
    }
    static BoxWire.Stock inspect(BlockEntity tile, BoxWire.Stock query) {
        return inspect(null, null, tile, query);
    }
    static Object handler(ServerLevel level, BlockPos pos, BlockEntity tile, Kind kind, int face) {
        return optional(tile,kind,face).orElse(null);
    }
    static PortGenerations.Handler resolve(ServerLevel level, BlockPos pos, BlockEntity tile, Kind kind, int face) {
        var token=optional(tile,kind,face);
        var server=level.getServer();
        return PortGenerations.Handler.watched(token.orElse(null),token,LazyOptional::isPresent,
            notify -> token.addListener(ignored -> server.execute(notify)));
    }
    private static LazyOptional<?> optional(BlockEntity tile, Kind kind, int face) {
        if (tile == null || tile.isRemoved() || tile instanceof ZoneProxyBlockEntity) return LazyOptional.empty();
        Direction side = face < 0 ? null : Direction.from3DDataValue(face);
        return switch (kind) {
            case ITEM -> tile.getCapability(BoxPlatform.items(), side);
            case FLUID -> tile.getCapability(BoxPlatform.fluids(), side);
            case ENERGY -> tile.getCapability(BoxPlatform.energy(), side);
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
        return new Resource(Kind.FLUID, ForgeRegistries.FLUIDS.getKey(stack.getFluid()).toString(), amount,
            stack.getTag() == null ? "" : stack.getTag().toString());
    }

    static FluidStack fluid(String id, String nbt, long amount) {
        if (amount == 0) return FluidStack.EMPTY;
        var key = ResourceLocation.tryParse(id);
        if (key == null || !ForgeRegistries.FLUIDS.containsKey(key)) return FluidStack.EMPTY;
        var stack = new FluidStack(ForgeRegistries.FLUIDS.getValue(key), (int) amount);
        if (!nbt.isEmpty()) stack.setTag(tag(nbt));
        return stack;
    }

    private static CompoundTag tag(String snbt) {
        try {
            return snbt.isEmpty() ? new CompoundTag() : TagParser.parseTag(snbt);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException invalid) {
            throw new IllegalArgumentException("无效代理资源 NBT", invalid);
        }
    }
}
