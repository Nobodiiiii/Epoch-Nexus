package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.item.*;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.registries.ForgeRegistries;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import java.nio.file.*;
import java.util.UUID;
import net.minecraft.nbt.*;
import net.minecraft.util.registry.*;
import net.minecraft.resources.*;
import net.minecraft.world.gen.FlatChunkGenerator;
import net.minecraft.world.gen.settings.DimensionGeneratorSettings;

public final class LegacyNativeAudit {
    public static void main(String[] args) throws Exception {
        Bootstrap.bootStrap();
        AttackClockAudit.run(NativeTerrainFixture.allocate(net.minecraft.entity.player.ServerPlayerEntity.class),false);
        // The launch-time registry bake populates the native state ID map.
        ((net.minecraftforge.registries.ForgeRegistry<Block>) ForgeRegistries.BLOCKS).bake();
        terrainExchange();
        readView();
        LegacyContent.STORED = LegacyContent.stored(new Item.Properties());
        ForgeRegistries.ITEMS.register(LegacyContent.STORED);
        ItemStack sword=new ItemStack(Items.DIAMOND_SWORD);
        sword.setDamageValue(23);
        HandlerChecks.exchange(new ItemStack(Items.RED_WOOL,4),new ItemStack(Items.EGG,7),sword);
        if (System.getProperty("nexus.audit.readTerrain") != null) return;
        proxyProjection();
        offsetModel();
        save();
        items();
        HandlerChecks.virtual();
        capabilityLifetime();
        HandlerChecks.exercise(new net.minecraftforge.items.ItemStackHandler(2),
            LegacyItems.resource(new ItemStack(Items.IRON_INGOT,4),4),4);
        HandlerChecks.exercise(new net.minecraftforge.fluids.capability.templates.FluidTank(2000),
            LegacyBuffer.resource(new net.minecraftforge.fluids.FluidStack(net.minecraft.fluid.Fluids.WATER,250),250),250);
        HandlerChecks.exercise(new net.minecraftforge.energy.EnergyStorage(1000),
            BoundaryTransferLedger.Resource.energy(128),128);
        System.out.println("PASS Forge 36 simulated and committed item, fluid and energy transfers");
    }

    private static void proxyProjection() throws Exception {
        net.minecraft.world.chunk.Chunk chunk = (net.minecraft.world.chunk.Chunk)
            NativeTerrainFixture.allocate(net.minecraft.world.chunk.Chunk.class);
        long pos = ZoneCells.pack(0, 0, 0);
        ProxyBlockFlags flags = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
            ProxyBlockFlags.CollisionShape.FULL, true, 13, ProxyBlockFlags.CAP_ITEM);
        int code = LegacyPlatform.proxyMeta(flags);
        rejectProjection(LegacyReceipts.of(chunk), pos, code);
        CompoundNBT data = new CompoundNBT(), boundary = new CompoundNBT();
        byte[] page = new byte[16 * 16 * 256 * 2];
        page[0] = (byte) flags.pack();
        page[1] = (byte) (flags.pack() >>> 8);
        boundary.putByteArray("flags", page);
        data.put("EpochNexusBoundary", boundary);
        LegacyReceipts.load(chunk, data);
        LegacyReceipts receipts = LegacyReceipts.of(chunk);
        for (int bit = 1; bit <= 256; bit <<= 1) rejectProjection(receipts, pos, code ^ bit);
        if (receipts.flags(pos, code) != flags.pack()) throw new AssertionError("Invalid stored proxy flags");
        System.out.println("PASS Forge 36 strict proxy projection and nine-bit block state");
    }

    private static void rejectProjection(LegacyReceipts receipts, long pos, int code) {
        try { receipts.flags(pos, code); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("Accepted missing or mismatched proxy flags");
    }

    private static void capabilityLifetime() {
        PortGenerations leases=new PortGenerations();
        net.minecraftforge.items.ItemStackHandler items=new net.minecraftforge.items.ItemStackHandler(1);
        net.minecraftforge.common.util.LazyOptional<?> source=net.minecraftforge.common.util.LazyOptional.of(() -> items);
        PortGenerations.Handler port=PortGenerations.Handler.watched(source.orElse(null),source,
            net.minecraftforge.common.util.LazyOptional::isPresent);
        long id=leases.observe(1,items,1);
        assert leases.bind(1,id,-1,BoundaryTransferLedger.Kind.ITEM,port);
        source.invalidate();
        assert !leases.permits(1,id,items,-1,BoundaryTransferLedger.Kind.ITEM);
        assert leases.observe(1,items,1)!=id;
    }

    private static void offsetModel() {
        ZoneBounds box = ZoneBounds.blockBox(-1,63,0,-1,63,0);
        net.minecraft.block.BlockState grass = net.minecraft.block.Blocks.GRASS.defaultBlockState();
        net.minecraft.client.renderer.BufferBuilder out = new net.minecraft.client.renderer.BufferBuilder(128);
        out.begin(7,net.minecraft.client.renderer.vertex.DefaultVertexFormats.BLOCK);
        net.minecraft.client.renderer.BlockRendererDispatcher draw = new net.minecraft.client.renderer.BlockRendererDispatcher(null,null) {
            @Override public boolean renderModel(net.minecraft.block.BlockState state, net.minecraft.util.math.BlockPos pos,
                    net.minecraft.world.IBlockDisplayReader region, com.mojang.blaze3d.matrix.MatrixStack stack,
                    com.mojang.blaze3d.vertex.IVertexBuilder builder, boolean cull, java.util.Random random,
                    net.minecraftforge.client.model.data.IModelData model) {
                net.minecraft.util.math.vector.Vector3d offset = state.getOffset(region,pos);
                for (int i=0; i<4; i++) builder.vertex(15+(float)offset.x+(i==1 || i==2 ? 1 : 0),
                    15+(float)offset.y+(i>=2 ? 1 : 0),.5f+(float)offset.z,1,1,1,1,0,0,0,0,0,1,0);
                return true;
            }
        };
        ZoneModelGeometry.configure(box,true,(x,y,z)->{});
        try {
            if (!LegacyNative.emitBlock(draw,grass,new net.minecraft.util.math.BlockPos(-1,63,0),null,null,out,false,null,null)
                    || ZoneModelGeometry.snapshot(box,true,(x,y,z,s)->s==grass).length!=1)
                throw new AssertionError("1.16 native offset range");
            System.out.println("PASS 1.16.5 native grass offset and chunk buffer range");
        } finally { ZoneModelGeometry.reset(); }
    }

    private static void readView() throws Exception {
        if (LegacyBlocks.Events.QUEUE == null) throw new AssertionError("Native block event queue");
        net.minecraft.world.server.ServerWorld world = (net.minecraft.world.server.ServerWorld)
            NativeTerrainFixture.allocate(net.minecraft.world.server.ServerWorld.class);
        net.minecraft.util.math.BlockPos stone = new net.minecraft.util.math.BlockPos(1,64,1);
        net.minecraft.util.math.BlockPos wet = new net.minecraft.util.math.BlockPos(2,64,1);
        for (net.minecraft.block.Block block : new net.minecraft.block.Block[]{
                net.minecraft.block.Blocks.AIR,net.minecraft.block.Blocks.GRASS_BLOCK,net.minecraft.block.Blocks.STONE,
                net.minecraft.block.Blocks.CHEST,net.minecraft.block.Blocks.BEDROCK,net.minecraft.block.Blocks.WATER,
                net.minecraft.block.Blocks.LAVA,net.minecraft.block.Blocks.REDSTONE_BLOCK,net.minecraft.block.Blocks.OAK_DOOR}) {
            boolean ok = LegacyBlocks.material(world,9,69,182,net.minecraft.block.Block.getId(block.defaultBlockState()));
            NativeTerrainFixture.check(ok == (block==net.minecraft.block.Blocks.AIR
                || block==net.minecraft.block.Blocks.GRASS_BLOCK || block==net.minecraft.block.Blocks.STONE),block.toString());
        }
        System.out.println("PASS 1.16.5 native material admission");
        NativeTerrainFixture.baseline(LegacyMobTerrain.class,world,x ->
            LegacyTerrainAccess.block(world,new net.minecraft.util.math.BlockPos(x,64,1)));
        try (NativeTerrainFixture fixture = new NativeTerrainFixture(LegacyMobTerrain.class,world)) {
            fixture.region(net.minecraft.world.Region.class,net.minecraft.world.World.class);
            NativeTerrainFixture.check(LegacyTerrainAccess.block(world,stone).getBlock()==net.minecraft.block.Blocks.STONE,"Identity");
            NativeTerrainFixture.check(LegacyTerrainAccess.combined(world,stone,2)==7,"Light");
            NativeTerrainFixture.check(!LegacyTerrainAccess.nativeCallback(world,stone),"Foreign callback");
            NativeTerrainFixture.check(LegacyTerrainAccess.collision(world,wet).bounds().maxY==.375,"Native collision");
            NativeTerrainFixture.check(LegacyTerrainAccess.fluid(world,wet).getType()==net.minecraft.fluid.Fluids.WATER,
                "Contained fluid");
        }
        NativeTerrainFixture.check(LegacyTerrainAccess.block(world,stone)==null,"Detached terrain");
        System.out.println("PASS 1.16.5 scoped terrain, light, collision and contained water");
    }

    static void save() throws Exception {
        Path root = Files.createTempDirectory("nexus116").toRealPath();
        try {
            new LevelNbt.Document(new LevelNbt.Compound().setCompound("Data",new LevelNbt.Compound()
                .setLong("RandomSeed",123456L))).write(root.resolve("level.dat"));
            BlockBoxManifest manifest = new BlockBoxManifest(UUID.randomUUID(),
                ZoneBounds.nativeColumn(new ChunkKey(0,0),"1.16.5",UUID.randomUUID()),"host","guest","1.16.5",BlockBoxManifest.State.CREATING,1,1);
            manifest.save(root);
            UUID player = UUID.randomUUID();
            SaveFormat.prepareBox(root,manifest,"Player",player);
            CompoundNBT data = CompressedStreamTools.readCompressed(manifest.peerWorld(root).resolve("level.dat").toFile()).getCompound("Data");
            if (data.getInt("DataVersion") != 2586 || !player.equals(data.getCompound("Player").getUUID("UUID")))
                throw new AssertionError(data);
            try (SimpleReloadableResourceManager manager = new SimpleReloadableResourceManager(ResourcePackType.SERVER_DATA)) {
                WorldSettingsImport<INBT> ops = WorldSettingsImport.create(NBTDynamicOps.INSTANCE,manager,DynamicRegistries.builtin());
                DimensionGeneratorSettings settings = DimensionGeneratorSettings.CODEC.parse(ops,data.get("WorldGenSettings"))
                    .getOrThrow(false,System.err::println);
                if (!(settings.overworld() instanceof FlatChunkGenerator) || settings.seed() != 123456 || settings.levels().size() != 3)
                    throw new AssertionError(data);
            }
            System.out.println("PASS 1.16.5 native level.dat and world generator codec");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                for (Path path : (Iterable<Path>)paths.sorted(java.util.Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }
    private static void items() throws Exception {
        ItemStack original = new ItemStack(Items.DIAMOND_PICKAXE);
        original.setDamageValue(42);
        original.getOrCreateTag().putLongArray("test",new long[]{Long.MAX_VALUE,Long.MIN_VALUE});
        ItemStack actual = LegacyItems.project(LegacyItems.capture(original));
        if (!ItemStack.matches(original,actual)) throw new AssertionError("Lost stack data");
        SnbtFields foreign = SnbtFields.parse("{id:\"example:machine\",Count:3b,tag:{opaque:77}}");
        ItemStack stored = LegacyItems.project(foreign);
        if (stored.getItem() != LegacyContent.STORED || !LegacyItems.nativeTag(LegacyItems.capture(stored)).equals(LegacyItems.nativeTag(foreign)))
            throw new AssertionError("Sealed item changed");
        System.out.println("PASS native stack durability and sealed payload");
    }

    private static void terrainExchange() throws Exception {
        CompoundNBT region = new CompoundNBT();
        TerrainPages.Writer<LegacyPalette.State> writer = LegacyTerrain.writer(region, TerrainSample.GRID);
        for (int i=0; i<TerrainSample.COUNT; i++)
            writer.add(LegacyStates.raw(Block.getId(ForgeRegistries.BLOCKS.getValue(
                new ResourceLocation(TerrainSample.name(i,LegacyBindings.VERSION))).defaultBlockState())), TerrainSample.flags(i));
        writer.finish();
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(region, bytes);
        TerrainSample.exchange(LegacyBindings.VERSION, bytes.toByteArray(), (from,encoded) -> {
            CompoundNBT data = CompressedStreamTools.readCompressed(new java.io.ByteArrayInputStream(encoded));
            TerrainPages<Integer> pages = LegacyTerrain.decodePages(data,TerrainSample.GRID,false,
                TerrainSample.receiver(from,LegacyBindings.VERSION,LegacyStates.REGISTRY),i -> false);
            for (int i=0; i<TerrainSample.COUNT; i++) {
                if (pages.state(i)==null) throw new AssertionError("Retained "+from+" cell "+i+" "+TerrainSample.name(i,from));
                TerrainSample.check(i,LegacyBindings.VERSION,LegacyStates.raw(pages.state(i)).name(),pages.proxy(i));
            }
        });
        CompoundNBT first = region.getList("pages", 10).getCompound(0);
        first.getList("palette", 10).getCompound(0).putString("Name", "minecraft:absent_state");
        if (LegacyTerrain.decodePages(region, TerrainSample.GRID, true).state(0) != null) throw new AssertionError("Lost retention");
        first.put("tiles", new ListNBT());
        try { LegacyTerrain.decodePages(region, TerrainSample.GRID, true); throw new AssertionError("Imported private state"); }
        catch (java.io.IOException expected) {}
    }
}
