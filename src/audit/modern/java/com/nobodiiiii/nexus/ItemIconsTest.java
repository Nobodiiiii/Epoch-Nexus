package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import static com.nobodiiiii.nexus.bridge.UnknownNbtFixture.check;

final class ItemIconsTest {
    private static BakedModel nativeModel(NativeImage pixels) {
        pixels.setPixelRGBA(0,0,0xff0055aa);
        pixels.setPixelRGBA(0,1,0x80ff0000);
        var sprite = ItemMeshFixture.sprite(pixels);
        var faces = new EnumMap<Direction,List<BakedQuad>>(Direction.class);
        for (var direction : Direction.values()) faces.put(direction,List.of());
        int[] data = new int[32];
        for (int i=0; i<4; i++) {
            float x = i==1 || i==2 ? 1 : 0, y = i>=2 ? 1 : 0;
            data[i*8] = Float.floatToIntBits(x);
            data[i*8+1] = Float.floatToIntBits(y);
            data[i*8+2] = Float.floatToIntBits(.75f);
            data[i*8+3] = -1;
            data[i*8+4] = Float.floatToIntBits(x==0 ? sprite.getU0() : sprite.getU1());
            data[i*8+5] = Float.floatToIntBits(y==0 ? sprite.getV1() : sprite.getV0());
        }
        faces.put(Direction.SOUTH,List.of(new BakedQuad(data,2,Direction.SOUTH,sprite,true)));
        int[] back = data.clone();
        for (int i=0; i<4; i++) {
            back[i*8] = data[(3-i)*8];
            back[i*8+1] = data[(3-i)*8+1];
            back[i*8+2] = Float.floatToIntBits(.25f);
        }
        var hand = ItemMeshFixture.hand();
        var none = ItemTransform.NO_TRANSFORM;
        var transforms = new ItemTransforms(hand,none,hand,hand,none,none,ItemModelAdapter.ground(.25f),hand);
        return new SimpleBakedModel(List.of(new BakedQuad(back,-1,Direction.NORTH,sprite,true)),
            faces,true,true,true,sprite,transforms,ItemOverrides.EMPTY);
    }

    private static void checkModel(BakedModel source, ItemModels.View view) {
        var mesh = view.mesh;
        check(mesh.gui3d && mesh.faces.length==2 && mesh.faces[0].vertices[2]==.75f && mesh.faces[1].vertices[2]==.25f,
            "Culled and unculled item faces lost their depth");
        check(mesh.faces[0].colors[0]==0xff332211 && mesh.faces[1].colors[0]==-1 && view.slots.length==1,
            "Baked tint or shared sprite");
        Map<ResourceLocation,BakedModel> registry = new HashMap<>();
        var key = new ModelResourceLocation(new ResourceLocation(ModIdentity.STORED_ITEM),"inventory");
        registry.put(key,source);
        StoredItemModel.install(registry);
        var base = (StoredItemModel)registry.get(key);
        check(!base.isGui3d() && base.isCustomRenderer() && base.forView(null)==base,"Flat fallback selection");
        BakedModel selected = base.forView(view);
        check(selected.isGui3d() && selected.isCustomRenderer() && selected==base.forView(view)
            && selected.getTransforms().ground.scale.y()==.25f,"Drop scatter and ground height");
        for (String name : List.of("GUI","GROUND","FIRST_PERSON_LEFT_HAND","FIRST_PERSON_RIGHT_HAND",
                "THIRD_PERSON_LEFT_HAND","THIRD_PERSON_RIGHT_HAND","FIXED")) {
            boolean left = name.contains("LEFT");
            float[] expected = ItemMeshFixture.pose(source,name,left);
            float[] actual = ItemMeshFixture.pose(selected,name,left);
            for (int i=0; i<16; i++) check(Math.abs(actual[i]-expected[i])<1e-5f,"Stored item transform "+name+" #"+i);
        }
        check(StoredItemModel.capture(selected,ItemStack.EMPTY,i -> -1)==null,"Recursive custom model capture");
    }

    static void verify() throws Exception {
        String key = ItemIconStore.key("1.7.10", "audit", "example:circuit");
        CompoundTag source = TagParser.parseTag("{id:'example:circuit',Count:7b,Slot:4b,NexusLegacyItemVersion:'1.7.10'}");
        CompoundTag wire = source.copy();
        wire.putString(ItemIconStore.TAG, key);
        var sealed = ItemTransfer.decode(wire);
        check(ItemTransfer.original(sealed).equals(source), "Display metadata entered the native payload");
        var stack = ItemStack.of(sealed);
        check(stack.getHoverName().getString().equals("example:circuit(1.7.10)"), "Source version suffix");
        var hotbar = new ModernHotbar();
        var slots = new ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        slots.set(7, stack.split(2));
        var moved = hotbar.decode(hotbar.encode(slots)).get(7);
        String reference=moved.getTag().getString(ItemIconStore.TAG);
        check(moved.getCount()==2 && ItemIconStore.reference(reference)
            && key.equals(ItemTransfer.ICONS.sources.peek(reference)), "Split lost its appearance");
        var alternate = wire.copy();
        alternate.putString(ItemIconStore.TAG, ItemIconStore.key("1.7.10","another","example:circuit"));
        check(ItemStack.isSameItemSameTags(moved,ItemStack.of(ItemTransfer.decode(alternate))),
            "Another producer's icon prevented native stacking");
        var vanilla = new ItemStack(Items.DIAMOND).save(new CompoundTag());
        var carried = vanilla.copy();
        carried.putString(ItemIconStore.TAG, key);
        check(ItemTransfer.decode(carried).equals(vanilla), "Native item acquired a proxy appearance");
        check(ItemTransfer.ICONS.label(ItemIconStore.key(Nexus.VERSION, "audit", "item"), "item").isEmpty(),
            "Same-version item was relabeled");

        var dir = Files.createTempDirectory("nexus-icon-test").toRealPath();
        String instance = System.getProperty("nexus.instanceId");
        try (NativeImage pixels = new NativeImage(2,2,true)) {
            System.setProperty("nexus.instanceId", "audit");
            BakedModel sourceModel = nativeModel(pixels);
            var store = new ItemIconStore(dir);
            var producer = new ItemIcons<String>("1.7.10", store);
            var consumer = new ItemIcons<String>(Nexus.VERSION, store);
            Set<Integer> slotsUsed = new HashSet<>();
            ItemIcons.Renderer<String> renderer = new ItemIcons.Renderer<>() {
                public ItemIconStore.Picture capture(String name) {
                    byte[] data = new byte[ItemIconStore.BYTES];
                    data[3] = (byte)255;
                    return new ItemIconStore.Picture(name, data);
                }
                public ItemMesh.Snapshot captureModel(String name) {
                    var result = StoredItemModel.capture(sourceModel,new ItemStack(Items.STONE),i -> i==2 ? 0x112233 : -1);
                    check(result!=null,"Static model capture failed");
                    return result;
                }
                public void uploadSprite(int page, int x, int y, ItemMesh.Sprite sprite) {
                    check(page==0 && x==0 && y==0 && (sprite.rgba()[0]&255)==0xaa && (sprite.rgba()[11]&255)==128,
                        "Source sprite pixel orientation / alpha");
                }
                public void upload(ItemIcons.Tile tile, byte[] data) {
                    check(slotsUsed.add(tile.index()) && data[3] == (byte)255, "Tile collision or invalid alpha");
                }
                public void release() { slotsUsed.clear(); }
            };
            check(producer.offer("example:circuit", () -> "电路板").equals(key), "Source icon key");
            producer.offer("example:circuit", () -> { throw new AssertionError("Repeated bake"); });
            producer.frame(true, renderer);
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (consumer.lookup(key) == null && System.nanoTime() < deadline) {
                consumer.frame(true, renderer);
                Thread.sleep(2);
            }
            check(consumer.label(key, "fallback").equals("电路板(1.7.10)"), "Wrong native display name");
            var cold=com.nobodiiiii.nexus.bridge.ItemIdentity.reference("example:circuit");
            while (consumer.lookup(cold)==null && System.nanoTime()<deadline) {
                consumer.frame(true,renderer);
                Thread.sleep(2);
            }
            check(consumer.label(cold,"fallback").equals("电路板(1.7.10)"),"Cold source lookup failed");
            check(consumer.models.peek(key)==null,"GUI label loaded the world mesh");
            while (consumer.models.lookup(key)==null && System.nanoTime()<deadline) {
                consumer.frame(true,renderer);
                Thread.sleep(2);
            }
            check(consumer.models.peek(key)!=null,"Native model handoff timed out");
            check(consumer.models.peek(cold)==consumer.models.peek(key),"Stable image and mesh lookup disagree");
            checkModel(sourceModel,consumer.models.peek(key));
            var keys = new ArrayList<String>();
            for (int i = 0; i < 256; i++) {
                String item = ItemIconStore.key("1.12.2", "audit", "variant" + i);
                keys.add(item);
                store.write(item, renderer.capture("variant" + i));
                consumer.lookup(item);
            }
            while (slotsUsed.size() < 257 && System.nanoTime() < deadline) {
                consumer.frame(true, renderer);
                Thread.sleep(2);
            }
            check(slotsUsed.size() == 257 && consumer.lookup(key) != null, "256 item working set");
            for (String item : keys) check(consumer.lookup(item) != null, "Lost cached tile");
            check(new ItemIcons.Tile(255, "").page() == 0 && new ItemIcons.Tile(256, "").page() == 1
                && new ItemIcons.Tile(4095, "").page() == 15 && ItemIcons.PAGE_SIZE == 1024,
                "4 MiB icon pages and 4096 icon capacity");
            try { store.read("../escape"); throw new AssertionError("Unexpected path"); }
            catch (IOException expected) { }
            consumer.frame(false, renderer);
            check(slotsUsed.isEmpty() && consumer.models.peek(key)==null, "Texture leak after world close");
        } finally {
            if (instance == null) System.clearProperty("nexus.instanceId");
            else System.setProperty("nexus.instanceId", instance);
            try (var files = Files.walk(dir)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS foreign mesh, native display transforms, drop height, GUI fallback and 257 cached tiles");
    }
}
