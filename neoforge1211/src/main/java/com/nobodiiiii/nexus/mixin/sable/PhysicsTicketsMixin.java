package com.nobodiiiii.nexus.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.nobodiiiii.nexus.SableTerrain;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

import java.util.Map;

/** Borrow the engine's own predicted section set, including its native ticket identities. */
@Pseudo
@Mixin(targets="dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager", remap=false)
abstract class PhysicsTicketsMixin implements SableTerrain.Tickets {
    @Shadow @Final private Map<SectionPos,?> physicsChunks;
    @Shadow @Final private Long2ObjectMap<?> forcedInhabitedChunks;

    @Override public Map<SectionPos,?> nexus$physicsChunks() { return physicsChunks; }

    @Override public boolean nexus$forcedColumn(int x,int z) {
        return forcedInhabitedChunks.containsKey(ChunkPos.asLong(x,z));
    }

    // update() registers the native section first. SableTerrain.prepare supplies
    // the complete, pinned collision pages before the first physics substep.
    @WrapOperation(method="addTicket", at=@At(value="INVOKE", target=
        "Ldev/ryanhcode/sable/api/physics/PhysicsPipeline;handleChunkSectionAddition(" +
        "Lnet/minecraft/world/level/chunk/LevelChunkSection;IIIZ)V"))
    private void nexus$addSection(@Coerce Object engine, LevelChunkSection section, int x, int y, int z,
                                  boolean flag, Operation<Void> original, @Local(argsOnly=true) Level level) {
        SableTerrain.registerSection(level, () -> original.call(engine,section,x,y,z,flag));
    }
}
