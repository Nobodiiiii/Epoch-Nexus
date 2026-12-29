package com.nobodiiiii.nexus;

import static com.nobodiiiii.nexus.HandlerChecks.exercise;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.TerrainSample;
import com.nobodiiiii.nexus.box.TerrainPages;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZonePanelState.Action;
import com.nobodiiiii.nexus.runtime.LevelNbt;
import com.nobodiiiii.nexus.runtime.SaveFormat;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.init.Bootstrap;
import net.minecraft.inventory.InventoryBasic;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.*;
import net.minecraft.world.WorldType;
import net.minecraft.world.gen.FlatGeneratorInfo;
import net.minecraft.world.storage.WorldInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Bootstrap vanilla registries in the patched dev binaries. No game entrypoint, login, world tick or window. */
public final class LegacyNativeAudit {
    private static final boolean CLASSIC = "1.7.10".equals(LegacyBindings.VERSION);

    public static void main(String[] args) throws Exception {
        if ("1.7.10".equals(LegacyBindings.VERSION) && !(LegacyNativeAudit.class.getClassLoader() instanceof net.minecraft.launchwrapper.LaunchClassLoader)) {
            java.net.URL[] urls = ((java.net.URLClassLoader)LegacyNativeAudit.class.getClassLoader()).getURLs();
            try (net.minecraft.launchwrapper.LaunchClassLoader loader = new net.minecraft.launchwrapper.LaunchClassLoader(urls)) {
                Class<?> fml = loader.loadClass("cpw.mods.fml.common.Loader");
                fml.getMethod("injectData",Object[].class).invoke(null,(Object)new Object[]{"7","10","99","99",
                    "1.7.10","9.05",new java.io.File("."),java.util.Collections.emptyList()});
                loader.loadClass(LegacyNativeAudit.class.getName()).getMethod("main",String[].class).invoke(null,(Object)args);
            }
            return;
        }
        Bootstrap.class.getDeclaredMethod(CLASSIC ? "func_151354_b" : "register").invoke(null);
        AttackClockAudit.run(NativeTerrainFixture.allocate(net.minecraft.entity.player.EntityPlayerMP.class),CLASSIC);
        check(LegacyBlocks.name(Block.getBlockById(1)).equals("minecraft:stone"), "Native vanilla registry");
        readView();
        terrainExchange();
        HandlerChecks.exchange(new ItemStack(Item.getItemById(35),4,14),new ItemStack(Item.getItemById(344),7),
            new ItemStack(Item.getItemById(276),1,23));
        if (System.getProperty("nexus.audit.readTerrain") != null) return;
        commands();
        metadata();
        nbt();
        inventory();
        itemSprites();
        droppedStack();
        inventoryButtons();
        terrain();
        proxyLighting();
        LegacyHandlersAudit.run();
        HandlerChecks.virtual();
    }

    private static void proxyLighting() throws Exception {
        net.minecraft.world.chunk.Chunk chunk = (net.minecraft.world.chunk.Chunk)
            NativeTerrainFixture.allocate(net.minecraft.world.chunk.Chunk.class);
        long pos = ZoneCells.pack(0, 0, 0);
        rejectProjection(LegacyReceipts.of(chunk), pos, 1);
        NBTTagCompound data = new NBTTagCompound(), boundary = new NBTTagCompound();
        byte[] page = new byte[16 * 16 * 256 * 2];
        boundary.setByteArray("flags", page);
        data.setTag("EpochNexusBoundary", boundary);
        LegacyReceipts.load(chunk, data);
        LegacyReceipts receipts = LegacyReceipts.of(chunk);
        rejectProjection(receipts, pos, 1);
        for (ProxyBlockFlags.CollisionShape shape : ProxyBlockFlags.CollisionShape.values()) {
            for (boolean opaque : new boolean[]{false, true}) for (int caps : new int[]{0, 7}) {
                ProxyBlockFlags flags = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, shape, opaque, 7, caps);
                int meta = LegacyPlatform.proxyMeta(flags);
                check(meta >= 0 && meta <= 15 && (meta & 3) == (shape.ordinal() & 3)
                    && (meta & 8) == (caps == 0 ? 0 : 8), "Light changed collision or tile metadata");
                check(LegacyPlatform.proxyOpacity(meta) == (opaque ? 15 : 0), "Missing native opacity");
                page[0] = (byte) flags.pack();
                page[1] = (byte) (flags.pack() >> 8);
                for (int bit = 1; bit <= 8; bit <<= 1) rejectProjection(receipts, pos, meta ^ bit);
                check(receipts.flags(pos, meta) == flags.pack(), "Invalid metadata changed stored proxy flags");
            }
        }
        for (boolean lava : new boolean[]{true, false}) for (int level = 0; level <= 8; level++) {
            ProxyBlockFlags flags = ProxyBlockFlags.liquid(lava, level);
            page[0] = (byte) flags.pack();
            page[1] = (byte) (flags.pack() >> 8);
            check(receipts.flags(pos, LegacyPlatform.proxyMeta(flags)) == flags.pack(),
                "Light metadata corrupted a liquid level");
        }
        System.out.println("PASS native proxy opacity, collision, capabilities and liquid metadata");
    }

    private static void rejectProjection(LegacyReceipts receipts, long pos, int meta) {
        try { receipts.flags(pos, meta); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("Accepted missing or mismatched proxy flags");
    }

    private static void readView() throws Exception {
        if (LegacyBlocks.Events.QUEUE == null) throw new AssertionError("Native block event queue");
        Class<?> type = net.minecraft.world.WorldServer.class;
        Object world = NativeTerrainFixture.allocate(type);
        for (String name : new String[]{"air","grass","stone","chest","bedrock","water","lava","redstone_block","wooden_door"}) {
            Block block = LegacyBlocks.registered("minecraft:" + name);
            check(block != null, name);
            boolean ok = LegacyBlocks.material((net.minecraft.world.WorldServer)world,9,69,182,LegacyStates.code(block,0));
            check(ok == ("air".equals(name) || "grass".equals(name) || "stone".equals(name)),name);
        }
        System.out.println("PASS legacy native material admission");
        Class<?> pos = CLASSIC ? null : Class.forName("net.minecraft.util.math.BlockPos");
        Object stone = CLASSIC ? null : pos.getConstructor(int.class,int.class,int.class).newInstance(1,64,1);
        Class<?>[] fields = CLASSIC ? new Class<?>[]{Object.class,int.class,int.class,int.class}
            : new Class<?>[]{Object.class,Object.class};
        Object[] args = CLASSIC ? new Object[]{world,1,64,1} : new Object[]{world,stone};
        java.lang.reflect.Method read = LegacyTerrainAccess.class.getMethod("block",fields);
        NativeTerrainFixture.baseline(LegacyMobTerrain.class,world,x -> CLASSIC
            ? read.invoke(null,world,x,64,1)
            : read.invoke(null,world,pos.getConstructor(int.class,int.class,int.class).newInstance(x,64,1)));
        check(read.invoke(null,args)==null,"Unscoped world read");
        try (NativeTerrainFixture fixture = new NativeTerrainFixture(LegacyMobTerrain.class,world)) {
            fixture.region(net.minecraft.world.ChunkCache.class,net.minecraft.world.World.class);
            Object result = read.invoke(null,args);
            Block b = CLASSIC ? (Block)result : (Block)Class.forName("net.minecraft.block.state.IBlockState")
                .getMethod("getBlock").invoke(result);
            check(b == Block.getBlockById(1),"Native terrain identity");
            check(((LegacyMobTerrain)fixture.state).identity(b,0).name().equals("minecraft:stone"),"Native lookup");
            Object[] pool = CLASSIC ? new Object[]{world,3,64,1}
                : new Object[]{world,pos.getConstructor(int.class,int.class,int.class).newInstance(3,64,1)};
            Object liquid = read.invoke(null,pool);
            Block water = CLASSIC ? (Block)liquid : (Block)Class.forName("net.minecraft.block.state.IBlockState")
                .getMethod("getBlock").invoke(liquid);
            check(water!=null && water==FluidRegistry.WATER.getBlock(),"Projected water state");
            check(LegacyMobTerrain.passable(com.nobodiiiii.nexus.terrain.TerrainCell.OPEN)
                && !LegacyMobTerrain.passable(com.nobodiiiii.nexus.terrain.TerrainCell.UNKNOWN),"Terrain path fallback");
            check(!(boolean)LegacyTerrainAccess.class.getMethod("nativeCallback",fields).invoke(null,args),"Foreign callback");
            check((int)LegacyTerrainAccess.class.getMethod("combined",fields).invoke(null,args)==9,"Sky and block light");
            if (CLASSIC) check((int)LegacyTerrainAccess.class.getMethod("meta",fields).invoke(null,args)==0,"Native metadata");
            Class<?> box = Class.forName(CLASSIC ? "net.minecraft.util.AxisAlignedBB" : "net.minecraft.util.math.AxisAlignedBB");
            Class<?>[] span = {double.class,double.class,double.class,double.class,double.class,double.class};
            Object[] coordinates = {2.0,64.0,1.0,3.0,65.0,2.0};
            Object query = CLASSIC ? box.getMethod("getBoundingBox",span).invoke(null,coordinates)
                : box.getConstructor(span).newInstance(coordinates);
            java.util.List<Object> shapes = new java.util.ArrayList<>();
            for (java.lang.reflect.Method method : LegacyTerrainAccess.class.getMethods()) if (method.getName().equals("collide")) {
                if (CLASSIC) method.invoke(null,null,world,2,64,1,query,shapes,null);
                else method.invoke(null,null,world,pos.getConstructor(int.class,int.class,int.class).newInstance(2,64,1),
                    query,shapes,null,false);
            }
            check(shapes.size()==1 && box.getField("maxY").getDouble(shapes.get(0))==64.375,"Native collision in world space");
        }
        check(read.invoke(null,args)==null,"Projection after detach");
        System.out.println("PASS " + LegacyBindings.VERSION + " scoped terrain, identity, lighting, collision and tile isolation");
    }

    private static void droppedStack() throws Exception {
        com.nobodiiiii.nexus.zone.ZoneUse.Point at = new com.nobodiiiii.nexus.zone.ZoneUse.Point(1.2, 64, -.5);
        com.nobodiiiii.nexus.runtime.DropLedger.Drop drop = new com.nobodiiiii.nexus.runtime.DropLedger.Drop(
            UUID.randomUUID(), at, at, new com.nobodiiiii.nexus.zone.ZoneUse.Point(.1, -.32, .04),
            "{id:'minecraft:stick',Count:5b}", 57, 9123, 23, 4, "tester", "thrower");
        net.minecraft.entity.item.EntityItem item = LegacyDrops.prepare(null, null, drop);
        check(item.getUniqueID().equals(drop.id()) && item.motionY == -.32 && item.posX == 1.2
            && LegacyDropAccess.delayed(item) && LegacyStacks.count(LegacyDropAccess.stack(item)) == 5,
            "Dropped stack native round trip");
    }

    private static void inventoryButtons() {
        // Creative inventory initializes inside the regular inventory on 1.7.10.
        // Both screens can allocate the same button ID, in reverse completion order.
        InventoryTarget peer = new InventoryTarget("1.20.1", "Forge", "peer", "1.20.1");
        InventoryTarget other = new InventoryTarget("1.18.2", "Forge", "other", "1.18.2");
        LegacyInput.InventoryButton creative = new LegacyInput.InventoryButton(0x4550, 4, 5, 80, peer.caption(), peer);
        LegacyInput.InventoryButton outer = new LegacyInput.InventoryButton(0x4550, 4, 5, 80, other.caption(), other);
        check(creative.target == peer && outer.target == other, "Nested inventory lost the active version binding");
        System.out.println("PASS " + LegacyBindings.VERSION + " nested native inventory button targets");
    }

    private static Action command(String line) {
        String[] args = line.split(" ");
        return LegacyCommands.parse(args[1], args, ChunkKey.at(-0.25, 17));
    }

    private static void commands() {
        UUID id = UUID.randomUUID();
        Action add = command("zone add peer");
        check("create".equals(add.name()) && add.chunk().equals(new ChunkKey(-1, 1)), "Column under player");
        ZoneBounds area = command("zone box -16 45 0 5 50 10 peer").bounds();
        check(area.minX == -16 && area.maxY == 51 && area.maxZ == 11, "Inclusive box coordinates");
        Action column = command("zone add peer -3 2").forNativeWorld(id, area, "1.20.1");
        ZoneBounds shape = column.bounds().forNativePair(LegacyBindings.VERSION, "1.20.1");
        check(shape.minX == -48 && shape.minZ == 32 && shape.minY == -64 && shape.maxY == 320
            && shape.contains(-47, 1024, 33), "Column command uses the target's height and unbounded player ownership");
        Action release = command("zone remove -3 2").forNativeWorld(id, shape, "1.20.1");
        check("releasePart".equals(release.name()) && shape.partId().equals(release.bounds().partId()), "Release by identity");
        check("auto".equals(command("zone border auto").value()) && "unlockAll".equals(command("zone unlock-all").name()),
            "Shared panel actions");
        for (String invalid : new String[]{"zone border maybe", "zone add peer 5", "zone box 1 2 3 peer"}) {
            try { command(invalid); throw new AssertionError("Accepted incomplete command " + invalid); }
            catch (IllegalArgumentException expected) {}
        }
        System.out.println("PASS " + LegacyBindings.VERSION + " native commands, column heights and exact release");
    }

    private static void metadata() throws Exception {
        Path root = Files.createTempDirectory("legacy-nexus-level").toRealPath();
        try {
            UUID id = UUID.randomUUID();
            long seed = -7643547547735268L;
            LevelNbt.Compound main = new LevelNbt.Compound().setCompound("WorldGenSettings",new LevelNbt.Compound().setLong("seed",seed))
                .setInt("SpawnX", 4).setInt("SpawnY", 64).setInt("SpawnZ", 9).setLong("Time",4321L);
            new LevelNbt.Document(new LevelNbt.Compound().setCompound("Data",main)).write(root.resolve("level.dat"));
            BlockBoxManifest box = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(-16,32,-2,-1,75,17),
                "host","peer",LegacyBindings.VERSION,BlockBoxManifest.State.CREATING,1,1);
            Path remote = Files.createDirectories(box.peerWorld(root));
            SaveFormat.prepareBox(root,box,"Player",id);
            NBTTagCompound data;
            try (java.io.InputStream in = Files.newInputStream(remote.resolve("level.dat"))) {
                data = CompressedStreamTools.readCompressed(in).getCompoundTag("Data");
            }
            WorldInfo info = new WorldInfo(data);
            check(info.getSeed()==seed && info.getTerrainType()==WorldType.FLAT && info.getSpawnX()==-8
                && info.getSpawnZ()==8 && info.getSpawnY()==32 && info.getWorldTotalTime()==4321L,"Native spawn, seed or time");
            check(!data.getBoolean("MapFeatures") && (CLASSIC ? !data.hasKey("DataVersion") : data.getInteger("DataVersion")==1343),
                "Legacy save version");
            FlatGeneratorInfo gen = FlatGeneratorInfo.createFlatGeneratorFromString(info.getGeneratorOptions());
            check(gen.getFlatLayers().size()==1 && gen.getWorldFeatures().isEmpty(),"Guest generator would decorate terrain");
            NBTTagCompound player = data.getCompoundTag("Player");
            check(id.equals(new UUID(player.getLong("UUIDMost"),player.getLong("UUIDLeast"))) && player.getInteger("Dimension")==0,
                "Player identity or dimension");
            System.out.println("PASS "+LegacyBindings.VERSION+" reads a native flat peer world from modern metadata");
        } finally { TestFiles.deleteTree(root); }
    }

    private static void nbt() throws Exception {
        NBTTagCompound root = new NBTTagCompound();
        root.setByteArray("bytes",new byte[]{-128,0,127});
        root.setIntArray("words",new int[]{-1,1000,Integer.MAX_VALUE});
        root.setString("display","储物箱 \"é\" \\ 层1");
        root.setInteger("count",42);
        root.setLong("amount",Long.MAX_VALUE);
        root.setByte("empty",(byte)0);
        root.setShort("fuel",(short)32501);
        root.setFloat("speed",.25f);
        root.setDouble("factor",-.012);
        NBTTagList list = new NBTTagList();
        NBTTagCompound child = new NBTTagCompound();
        child.setString("complex.key","1b");
        list.appendTag(child);
        root.setTag("items",list);
        NBTTagCompound result = LegacyItems.nativeTag(LegacyItems.fields(root));
        check(root.equals(result),"NBT conversion lost a type "+result);
        System.out.println("PASS "+LegacyBindings.VERSION+" native NBT, Unicode, numeric widths and arrays");
    }

    private static void itemSprites() throws Exception {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(256,512,java.awt.image.BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1,1,0xff345678);
        image.setRGB(255,255,0x88123456);
        image.setRGB(1,257,0xffffffff);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image,"png",bytes);
        LegacyItemIcons.Frame frame = LegacyItemIcons.decode(new java.io.ByteArrayInputStream(bytes.toByteArray()),256,256);
        check(frame.width==128 && frame.height==128 && frame.argb[0]==0xff345678
            && frame.argb[frame.argb.length-1]==0x88123456,"Static sprite first-frame sampling or alpha");
        System.out.println("PASS "+LegacyBindings.VERSION+" high-resolution item sprite downsampling");
    }

    private static void inventory() throws Exception {
        InventoryBasic storage = new InventoryBasic("inventory",false,CLASSIC ? 40 : 41);
        storage.setInventorySlotContents(0,new ItemStack(Item.getItemById(264),12));
        ItemStack tool = new ItemStack(Item.getItemById(276),1,17);
        tool.setStackDisplayName("工具");
        storage.setInventorySlotContents(8,tool);
        storage.setInventorySlotContents(36,new ItemStack(Item.getItemById(313),1));
        String serialized = LegacyItems.inventory(storage,null);
        LegacyItems.Prepared nativeItems = new LegacyItems.Prepared(storage.getSizeInventory(),serialized);
        check(LegacyStacks.count(nativeItems.contents[0])==12 && nativeItems.contents[0].getItem()==Item.getItemById(264),
            "Diamond stack "+serialized);
        check(nativeItems.contents[8].getItem()==tool.getItem() && nativeItems.contents[8].getItemDamage()==17
            && nativeItems.contents[8].getDisplayName().equals("工具"),"Damaged custom item "+serialized);
        check(nativeItems.contents[36].getItem()==Item.getItemById(313),"Armor slots");
        LegacyHotbar bar = new LegacyHotbar(null);
        String key = com.nobodiiiii.nexus.bridge.ItemIconStore.key("1.20.1", "audit", "cherry");
        String remote = "[{Slot:2b,id:\"minecraft:cherry_planks\",Count:12b,NexusItemView:\"" + key + "\"}]";
        ItemStack sealed = bar.decode(remote).get(2);
        check(sealed.getDisplayName().equals("minecraft:cherry_planks(1.20.1)") &&
            !LegacyItems.capture(sealed).has("NexusItemView") && LegacyItems.display(sealed).get("NexusItemView").equals(key),
            "Legacy item view must be separate from restorable stack data");
        check(bar.encode(bar.decode(remote)).contains(key), "Lost item view on legacy hotbar");
        java.util.List<ItemStack> preview = bar.decode("[{Slot:5b,id:\"minecraft:cherry_planks\",Count:12b}]");
        check(preview.size() == 9 && preview.get(5).getItem() == LegacyContent.STORED
            && LegacyInput.remoteBlock(preview.get(5), false), "Sealed block lost placement intent");
        LegacyStacks.count(preview.get(5), 11);
        String encoded = bar.encode(preview);
        check(encoded.contains("minecraft:cherry_planks") && !encoded.contains("unavailable_item")
            && LegacyStacks.count(bar.decode(encoded).get(5)) == 11, "Native preview lost stack, count or slot");
        System.out.println("PASS " + LegacyBindings.VERSION + " sealed cherry planks -> native hotbar slot 5");
        String other = "[{Slot:3b,id:\"example:machine\",Count:9b,tag:{id:712,custom:[I;4,8]}},"
            + "{Slot:-106b,id:\"minecraft:diamond\",Count:2b}]";
        LegacyItems.Prepared incoming = new LegacyItems.Prepared(storage.getSizeInventory(),other);
        incoming.install(storage);
        check(storage.getStackInSlot(3).getItem()==LegacyContent.STORED,"Private item was not sealed");
        LegacyStacks.count(storage.getStackInSlot(3),5);
        check(LegacyItems.stored(storage).equals(java.util.Collections.singletonList("example:machine × 5")), "Sealed item panel");
        String returned = LegacyItems.inventory(storage,incoming.offhand);
        check(returned.contains("example:machine") && returned.contains("712") && returned.contains("diamond")
            && LegacyItems.capture(storage.getStackInSlot(3)).integer("Count",0)==5,"Envelope and offhand "+returned);
        System.out.println("PASS "+LegacyBindings.VERSION+" vanilla inventory, equipment, durability, sealed item counts and offhand");
    }

    private static void terrainExchange() throws Exception {
        NBTTagCompound region = new NBTTagCompound();
        TerrainPages.Writer<LegacyPalette.State> writer = LegacyTerrain.writer(region, TerrainSample.GRID);
        com.nobodiiiii.nexus.bridge.BlockContext.Lookup lookup=new com.nobodiiiii.nexus.bridge.BlockContext.Lookup() {
            public String state(int x,int y,int z) throws java.io.IOException {
                return LegacyPalette.raw(x==1 && y==64 && z==0 ? 17<<4 : 0).text();
            }
            public boolean solid(int x,int y,int z) { return false; }
        };
        java.util.Map<String,LegacyPalette.State> states=new java.util.HashMap<>();
        for (int i=0; i<TerrainSample.COUNT; i++) {
            String name=TerrainSample.name(i,LegacyBindings.VERSION);
            LegacyPalette.State state=states.get(name);
            if (state==null) {
                int code=LegacyPalette.item(name.equals("minecraft:oak_wood") ? "minecraft:oak_bark" : name);
                check(code>=0,"Missing legacy fixture "+name);
                if (name.equals("minecraft:birch_leaves")) code|=4;
                state=LegacyStates.transfer(Block.getBlockById(code>>4),code&15,0,64,0,lookup);
                states.put(name,state);
            }
            writer.add(state,TerrainSample.flags(i));
        }
        writer.finish();
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(region, bytes);
        TerrainSample.exchange(LegacyBindings.VERSION, bytes.toByteArray(), (from,encoded) -> {
            NBTTagCompound data = CompressedStreamTools.readCompressed(new java.io.ByteArrayInputStream(encoded));
            TerrainPages<Integer> pages = LegacyTerrain.decodePages(data,TerrainSample.GRID,false,
                TerrainSample.receiver(from,LegacyBindings.VERSION,LegacyStates.REGISTRY),i -> false);
            for (int i=0; i<TerrainSample.COUNT; i++) {
                if (pages.state(i)==null) throw new AssertionError("Retained "+from+" cell "+i+" "+TerrainSample.name(i,from));
                TerrainSample.check(i,LegacyBindings.VERSION,LegacyPalette.raw(pages.state(i)).name(),pages.proxy(i));
            }
        });
        NBTTagCompound first = region.getTagList("pages", 10).getCompoundTagAt(0);
        NBTTagCompound invalid=first.getTagList("palette",10).getCompoundTagAt(0);
        invalid.setString("Name","minecraft:absent_state");
        invalid.setString("NativeName","minecraft:absent_state");
        check(LegacyTerrain.decodePages(region, TerrainSample.GRID, true).state(0) == null, "Retain an unsupported state");
        first.setTag("tiles", new NBTTagList());
        try { LegacyTerrain.decodePages(region, TerrainSample.GRID, true); throw new AssertionError("Imported private state"); }
        catch (java.io.IOException expected) {}
    }

    private static void terrain() throws Exception {
        check(LegacyBlocks.supports(Block.getBlockById(1),1) != CLASSIC,"Granite must not become unregistered stone");
        check(LegacyBlocks.supports(Block.getBlockById(19),1) != CLASSIC,"Unsupported wet sponge");
        int upper=LegacyStates.decode(new LegacyPalette.State("minecraft:tall_grass",java.util.Collections.singletonMap("half","upper")));
        check((upper>>4)==175 && (upper&8)!=0 && LegacyBlocks.supports(Block.getBlockById(175),upper&15),
            "Invalid native metadata for the upper half of a double plant");
        check("minecraft:oak_bark".equals(LegacyPalette.itemName(17<<4|12))
            && "minecraft:oak_wood".equals(LegacyPalette.raw(17<<4|12).name()),"Item and block identities crossed");
        java.util.Map<String,String> wet=new java.util.TreeMap<>();
        wet.put("distance","3");
        wet.put("persistent","true");
        wet.put("waterlogged","true");
        for (LegacyPalette.State invalid : new LegacyPalette.State[]{
                new LegacyPalette.State("minecraft:oak_wood",java.util.Collections.singletonMap("axis","x")),
                new LegacyPalette.State("minecraft:oak_leaves",wet)}) {
            try { LegacyStates.decode(invalid); throw new AssertionError("Lossy projection "+invalid); }
            catch (java.io.IOException expected) {}
        }
        ItemStack granite = LegacyItems.project(com.nobodiiiii.nexus.bridge.SnbtFields.parse("{id:\"minecraft:granite\",Count:1b}"));
        check((granite.getItem()==LegacyContent.STORED)==CLASSIC,"Granite item must survive the older registry");
        check(LegacyBlocks.supports(Block.getBlockById(35), 4),"Native wool metadata");
        int count = 0;
        for (int id : new int[]{0,1,2,3,4,5,7,12,13,14,15,16,17,20,35,41,42,45,49,56,57,79,80,87,89,121}) {
            int code = id << 4;
            LegacyPalette.State source = LegacyPalette.raw(code);
            int after = LegacyPalette.project(LegacyPalette.State.parse(source.text()));
            check(after == code,"Changed block "+source+" "+after);
            check(Block.getBlockById(id) != null && LegacyBlocks.supports(Block.getBlockById(id),0),"Missing native block "+source);
            count++;
        }
        System.out.println("PASS "+LegacyBindings.VERSION+" native palette and "+count+" common terrain states");
    }

    static void resources(Object items, Object tank, Object energy) {
        Resource iron = LegacyItems.resource(new ItemStack(Item.getItemById(265), 4), 4);
        check(iron != null && "minecraft:iron_ingot".equals(iron.id()), "Portable inventory sample");
        exercise(items, iron, 4);
        Resource water = LegacyBuffer.resource(new FluidStack(FluidRegistry.WATER, 250), 250);
        check(water != null && "minecraft:water".equals(water.id()), "Portable fluid sample " + water);
        exercise(tank, water, 250);
        if (energy != null) exercise(energy, Resource.energy(128), 128);
        else check(LegacyHandlers.move(items, 2, Resource.energy(1), 1, true, false) == 0,
            "A native inventory without an energy API cannot receive energy");
        System.out.println("PASS " + LegacyBindings.VERSION + " native handler simulation and exact debit/credit for items, fluid"
            + (energy != null ? " and Forge Energy" : ""));
    }

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }
}
