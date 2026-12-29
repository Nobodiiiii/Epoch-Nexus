package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.shapes.Shapes;

import java.util.List;
import java.util.Map;
import static com.nobodiiiii.nexus.NativeTerrainFixture.check;

final class NativeTerrainAudit {
    static void verify(ServerLevel world) throws Exception {
        camera();
        var stone = new BlockPos(1,64,1);
        var wet = new BlockPos(2,64,1);
        var wood = Blocks.OAK_STAIRS.defaultBlockState();
        ZoneMovementHandoffTest.bindForgeAttributes();
        var pig = new Pig(EntityType.PIG,world);
        UnknownNbtPlatform.registerUnknown();
        var proxy = new com.nobodiiiii.nexus.box.ZoneProxyBlock();
        UnknownNbtTest.bind(Nexus.ZONE_PROXY,proxy);
        check(ModernTerrain.resolve(ModernTerrain.identity(wood)).orElseThrow() == wood,"Native property round trip");
        check(ModernTerrain.resolve(new TerrainCell.State("minecraft:stone",Map.of("bogus","yes"))).isEmpty(),
            "Accepted a lossy block identity");
        var chest = ModernTerrain.identity(Blocks.CHEST.defaultBlockState());
        check(chest.name().equals("minecraft:chest") && !chest.exact() && ModernTerrain.resolve(chest).isEmpty(),
            "Foreign block entity or missing identity");
        check(ModernTerrain.block(world,stone)==null,"Disk reads outside simulation must remain native");
        NativeTerrainFixture.baseline(ModernTerrain.class,world,x -> ModernTerrain.block(world,new BlockPos(x,64,1)));
        try (var fixture = new NativeTerrainFixture(ModernTerrain.class,world)) {
            fixture.region(PathNavigationRegion.class,Level.class);
            check(ModernTerrain.block(world,stone).is(Blocks.STONE),"Remote identity");
            var section = NativeTerrainFixture.allocate(net.minecraft.world.level.chunk.LevelChunkSection.class);
            var palette = NativeTerrainFixture.allocate(net.minecraft.world.level.chunk.PalettedContainer.class);
            var column = new com.nobodiiiii.nexus.bridge.ChunkKey(0,0);
            fixture.state.sections.bind(column,4,section,palette);
            check(ModernTerrain.sectionBlock(section,1,0,1).is(Blocks.STONE)
                && ModernTerrain.sectionBlock(palette,1,0,1).is(Blocks.STONE) && ModernTerrain.sectionEmpty(section)==0,
                "Section, container and native empty check disagreed");
            int[] counts = {0,0};
            check(!ModernTerrain.nativeCounts(palette,(state,amount) -> {
                counts[0]+=amount;
                if (state.is(Blocks.STONE)) counts[1]+=amount;
            }) && counts[0]==4096 && counts[1]==256,"Palette count leaked parked states");
            check(ModernTerrain.paletteMatches(palette,state -> state.is(Blocks.STONE))==1
                && !ModernTerrain.paletteWritable(palette,17),"Palette match or write fence");
            ModernTerrain.tickMachine((level,pos,state,be) -> {
                var guard = ModernTerrain.block(level,stone);
                check(guard.getBlock()==proxy && guard.getDestroySpeed(level,stone)<0
                    && guard.getPistonPushReaction()==net.minecraft.world.level.material.PushReaction.BLOCK,
                    "Foreign material must reject native capture before the first write");
                check(ModernTerrain.sectionBlock(section,1,0,1)==guard
                    && ModernTerrain.sectionBlock(palette,1,0,1)==guard
                    && ModernTerrain.paletteMatches(palette,s -> s.is(Blocks.STONE))==0
                    && ModernTerrain.paletteWrite(palette,17)==guard,"Material escaped through storage");
                check(ModernTerrain.block(level,new BlockPos(-1,64,-1))==null
                    && ModernTerrain.brightness(level,LightLayer.SKY,stone)==9,
                    "Local machine or projected light regression");
            },world,stone,wood,null);
            fixture.state.sections.remove(column);
            check(ModernTerrain.sectionBlock(section,1,0,1)==null && ModernTerrain.sectionEmpty(section)<0,
                "Orphaned native section retained a projection");
            check(ModernTerrain.block(world,new BlockPos(4,64,1)).getBlock()==proxy,"Foreign machine exposed native behaviour");
            check(ModernTerrain.ground(wood,pig,stone).getBlock()==proxy
                && ModernTerrain.ground(wood,pig,new BlockPos(-1,64,-1))==wood,"Foreign landing callback");
            check(ModernTerrain.block(world,new BlockPos(-1,64,-1))==null,"Native state was hidden");
            check(ModernTerrain.block(new Object(),stone)==null,"Read from a different world");
            check(ModernTerrain.brightness(world,LightLayer.BLOCK,stone)==3 && ModernTerrain.rawBrightness(world,stone,2)==7,
                "Projected lighting");
            check(ModernTerrain.path(world,wet,PathComputationType.WATER)==1 && ModernTerrain.path(world,wet,PathComputationType.LAND)==0,
                "Water and land path masks");
            check(ModernTerrain.liquid(world,wet).getType()==Fluids.WATER,"Contained fluid");
            check(ModernTerrain.collision(world,wet).bounds().maxY==.375,"Source collision shape");
            check(ModernTerrain.collision(world,new BlockPos(100,64,0))==Shapes.block(),"Cold page must stop movement");
            check(!ModernTerrain.nativeCallback(world,stone) && ModernTerrain.nativeCallback(world,new BlockPos(-1,64,-1)),
                "Leaked a projected block callback");
            try {
                ModernTerrain.tickMachine((level,pos,state,be) -> { throw new IllegalStateException("fixture"); },
                    world,stone,Blocks.STONE.defaultBlockState(),null);
                throw new AssertionError("Machine exception was hidden");
            } catch (IllegalStateException expected) {
                check(ZoneWorld.reading()==fixture.state,"Nested machine exception lost original scope");
            }
        }
        check(ModernTerrain.block(world,stone)==null,"Detached scope still served reads");
        check(ModernTerrain.mark(pig) && ModernTerrain.nativeMob(pig) && NativeDynamics.capture(pig)==null,
            "Native animal entered shared column payload");
        var tag = pig.saveWithoutId(new CompoundTag());
        var restored = new Pig(EntityType.PIG,world);
        restored.load(tag);
        check(ModernTerrain.nativeMob(restored),"Native save lost version");
        var disk = new ChunkEntities<Entity>(new ChunkPos(0,0),List.of(restored));
        check(ModernTerrain.nativePage(disk,List.of(pig)).getEntities().toList().equals(List.of(restored)),
            "Repeated projected UUID replaced native animal");
        restored.getPersistentData().putString(ZoneWorld.MOB_ORIGIN,"different");
        check(!ModernTerrain.mark(restored) && !ModernTerrain.nativeMob(restored),"Stolen animal version");
        System.out.println("PASS " + Nexus.VERSION + " scoped machine + mob terrain, shapes, light, water, native entity storage");
    }

    private static void camera() throws Exception {
        var bounds = ZoneBounds.blockBox(-4,60,-40,4,72,-30);
        var config = new ZoneFrameSync.Config(new ZoneFrameWire.RenderLayout(1,1,640,360),bounds,1,0,null,1,1);
        var crop = new ZoneCameraMath.ScissorRect(20,60,159,198);
        var camera = new ZoneCameraMath.CameraFramePacket(1,new ZoneCameraMath.Vec3(0,64,0),0,0,0,70,
            .05f,96,640,360,0,1,1,1,bounds,null,bounds,crop);
        var sample = new ZoneFrameSync.Sample(camera,ZoneCells.EMPTY,1,0,0,0,64,0,0);
        var encode = ZoneFrameSync.class.getDeclaredMethod("encode",ZoneFrameSync.Sample.class);
        var read = ZoneFrameSync.class.getDeclaredMethod("read",com.google.gson.JsonObject.class,ZoneFrameSync.Config.class,ZoneBounds.class);
        encode.setAccessible(true);
        read.setAccessible(true);
        var wire = (com.google.gson.JsonObject)encode.invoke(null,sample);
        var donor = (ZoneCameraMath.CameraFramePacket)read.invoke(null,wire,config,bounds);
        var visible = ZoneCameraMath.peerArea(donor,false);
        check(visible != null && visible.left==20 && visible.top==60 && visible.right==159 && visible.bottom==198
            && ZoneCameraMath.scissor(donor)==null,"Actor crop was lost or altered terrain ownership in transit");
        wire.getAsJsonArray("actors").set(2,new com.google.gson.JsonPrimitive(641));
        try {
            read.invoke(null,wire,config,bounds);
            throw new AssertionError("Out-of-bounds actor crop");
        } catch (java.lang.reflect.InvocationTargetException rejected) {
            if (!(rejected.getCause() instanceof IllegalArgumentException)) throw rejected;
        }
        System.out.println("PASS donor camera transports and validates the actor crop independently of terrain");
    }
}
