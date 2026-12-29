package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import com.nobodiiiii.nexus.bridge.ItemMesh.Context;
import com.nobodiiiii.nexus.bridge.ItemMesh.Snapshot;
import com.nobodiiiii.nexus.bridge.ItemModelStore;
import com.nobodiiiii.nexus.bridge.TestFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Portable cache and geometry contract. Runs on Java 8 and Java 17 without a graphics context. */
public final class ItemModelsTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static String key(int i) { return ItemIconStore.key("1.7.10","source","mesh-"+i); }

    private static Snapshot model(int rgb, int size) {
        var builder = new ItemMesh.Builder(true);
        Object token = new Object();
        int sprite = builder.sprite(token,size,size,(x,y) -> 0xff000000 | rgb);
        check(builder.sprite(token,size,size,(x,y) -> { throw new AssertionError("Repeated capture"); }) == sprite,
            "Sprite reference");
        builder.transform(Context.GROUND,new float[]{.25f,0,0,0, 0,.25f,0,0, 0,0,.25f,0, 0,.1875f,0,1});
        builder.transform(Context.FIRST_PERSON_LEFT_HAND,new float[]{0,0,-.4f,0, 0,.4f,0,0, .4f,0,0,0, .2f,0,0,1});
        int[] vertices = new int[32];
        for (int i=0; i<4; i++) {
            int p=i*8;
            float x = i == 1 || i == 2 ? 1 : 0, y = i >= 2 ? 1 : 0;
            vertices[p] = Float.floatToIntBits(x);
            vertices[p+1] = Float.floatToIntBits(y);
            vertices[p+2] = Float.floatToIntBits(1);
            vertices[p+3] = 0xff80ffff;
            vertices[p+4] = Float.floatToIntBits(.25f+x*.125f);
            vertices[p+5] = Float.floatToIntBits(.5f+(1-y)*.25f);
        }
        builder.baked(sprite,vertices,.25f,.375f,.5f,.75f,0x8040ff);
        builder.face(sprite,new float[]{0,0,0,0,0, 0,0,1,1,0, 0,1,1,1,1, 0,1,0,0,1},-1);
        return builder.build();
    }

    private static void codec(ItemModelStore store, Path dir) throws Exception {
        var snapshot = model(0x123456,256);
        store.write(key(0),snapshot);
        var decoded = store.read(key(0));
        var mesh = decoded.mesh();
        var pixels = decoded.sprites()[0];
        check(mesh.gui3d && mesh.faces.length==2 && decoded.sprites().length==1,"Geometry topology");
        check(pixels.width()==128 && pixels.height()==128 && pixels.rgba()[0]==0x56
            && pixels.rgba()[2]==0x12 && pixels.rgba()[3]==-1,"RGBA / downsample");
        check(mesh.faces[0].nz==1 && mesh.faces[1].nx==-1,"Quad normals");
        check(mesh.faces[0].vertices[3]==0 && mesh.faces[0].vertices[4]==1 && mesh.faces[0].vertices[8]==1,
            "Atlas-relative UV leaked into cache");
        check(mesh.faces[0].colors[0]==0xff804080,"Source tint or vertex color lost");
        check(mesh.groundScale()==.25f && mesh.transform(Context.GROUND)[13]==.1875f,"Ground pose");
        check(Math.abs(mesh.normal(Context.FIRST_PERSON_LEFT_HAND)[2]+1)<.00001f
            && mesh.normal(Context.FIRST_PERSON_RIGHT_HAND)[0]==1,"Normal matrix or hand selection");
        check(Context.of("GUI")==null && Context.of("NONE")==null && Context.of("FIXED")==Context.FIXED,"World contexts");
        store.write(key(0),null);
        check(store.read(key(0))==null,"Dynamic replacement retained a stale mesh");
        try { store.read("../bad"); throw new AssertionError("Unsafe model path"); }
        catch (IOException expected) { }
        snapshot.mesh().faces[0].vertices[0] = Float.NaN;
        store.write(key(0),snapshot);
        try { store.read(key(0)); throw new AssertionError("Non-finite coordinate"); }
        catch (IOException expected) { }
        Path path = dir.resolve(key(0).substring(key(0).length()-2)).resolve(key(0)+".mesh");
        Files.write(path,new byte[513*1024]);
        try { store.read(key(0)); throw new AssertionError("Oversize file"); }
        catch (IOException expected) { }
        Files.write(path,new byte[]{1,2,3});
        try { store.read(key(0)); throw new AssertionError("Truncated model"); }
        catch (IOException expected) { }
        var builder = new ItemMesh.Builder(false);
        for (int i=0; i<4; i++) builder.sprite(new Object(),128,128,(x,y)->-1);
        try { builder.sprite(new Object(),1,1,(x,y)->-1); throw new AssertionError("Unbounded pixels"); }
        catch (IllegalArgumentException expected) { }
        try {
            for (int i=0; i<=ItemMesh.MAX_FACES; i++) builder.face(0,new float[20],-1);
            throw new AssertionError("Unbounded geometry");
        } catch (IllegalArgumentException expected) { }
    }

    private static ItemModels.View fetch(ItemModels cache, int i, ItemModels.Atlas atlas) {
        cache.lookup(key(i));
        cache.frame(atlas);
        return cache.peek(key(i));
    }

    private static void extendedUvs(ItemModelStore store) throws Exception {
        var builder = new ItemMesh.Builder(true);
        int sprite = builder.sprite(new Object(),16,16,(x,y) -> -1);
        int[] data = new int[32];
        for (int i=0; i<4; i++) {
            int p = i*8;
            boolean right = i==1 || i==2, top = i>=2;
            data[p] = Float.floatToIntBits(right ? 1 : 0);
            data[p+1] = Float.floatToIntBits(top ? 1 : 0);
            data[p+3] = -1;
            // Sprite-local range [-.25, 1.25] within a larger source atlas.
            data[p+4] = Float.floatToIntBits(.5f + (right ? 1.25f : -.25f) / 128);
            data[p+5] = Float.floatToIntBits(.25f + (top ? -.25f : 1.25f) / 64);
        }
        builder.baked(sprite,data,.5f,.5f+1f/128,.25f,.25f+1f/64,-1);
        builder.face(sprite,new float[]{0,0,1,0,0, 1,0,1,1,0, 1,1,1,1,1, 0,1,1,0,1},-1);
        var snapshot = builder.build();
        store.write(key(22),snapshot);
        var cache = new ItemModels("1.20.1",store,Runnable::run);
        var view = fetch(cache,22,(page,x,y,pixels) -> {});
        check(view!=null && view.mesh.faces.length==2 && view.mesh.faces[0].nz==1,"Extended UV lost geometry");
        float[] points = view.mesh.faces[0].vertices;
        check(points[3]==-.25f && points[8]==1.25f && points[4]==1.25f && points[14]==-.25f,"UV round trip");
        var slot = view.slots[0];
        check(slot.u(points[3])==slot.u(0) && slot.u(points[8])==slot.u(1)
            && slot.v(points[4])==slot.v(1) && slot.v(points[14])==slot.v(0)
            && slot.u(1)*ItemModels.PAGE_SIZE < slot.x+slot.width
            && slot.v(1)*ItemModels.PAGE_SIZE < slot.y+slot.height,"UV escaped its atlas slot");
        for (float invalid : new float[]{Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY}) {
            float[] bad = points.clone();
            bad[3] = invalid;
            try { builder.face(sprite,bad,-1); throw new AssertionError("Non-finite U accepted"); }
            catch (IllegalArgumentException expected) { }
            snapshot.mesh().faces[0].vertices[4] = invalid;
            store.write(key(22),snapshot);
            try { store.read(key(22)); throw new AssertionError("Non-finite V accepted from disk"); }
            catch (IOException expected) { }
        }
    }

    private static void cache(ItemModelStore store) throws Exception {
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        var slow = new ItemModels("1.20.1",store,queue::addLast);
        store.write(key(1),model(0x556677,16));
        check(slow.peek(key(1))==null && queue.isEmpty(),"GUI triggered mesh loading");
        slow.lookup(ItemIconStore.key("1.20.1","local","item"));
        slow.lookup("../invalid");
        check(queue.isEmpty(),"Native item or unsafe key triggered a read");
        for (int i=1; i<=32; i++) { slow.lookup(key(i)); slow.lookup(key(i)); }
        check(queue.size()==4,"Unbounded asynchronous reads");
        slow.reset();
        while (!queue.isEmpty()) queue.removeFirst().run();
        slow.frame((page,x,y,sprite)->{throw new AssertionError("Late upload after reload");});

        // Two residents. A third evicts the older view without disturbing shared pixels.
        var small = new ItemModels("1.20.1",store,Runnable::run,8000,1);
        int[] uploads = {0};
        ItemModels.Atlas atlas = (page,x,y,sprite) -> {
            check(page==0 && x>=0 && y>=0 && x+sprite.width()<=ItemModels.PAGE_SIZE
                && y+sprite.height()<=ItemModels.PAGE_SIZE,"Atlas overflow");
            uploads[0]++;
        };
        store.write(key(2),model(0x556677,16));
        store.write(key(3),model(0x224466,16));
        var first = fetch(small,1,atlas);
        check(first!=null && first.slots[0]==fetch(small,2,atlas).slots[0] && uploads[0]==1,"Content deduplication");
        check(fetch(small,1,atlas)==first && fetch(small,3,atlas)!=null && uploads[0]==2,"Working set reuse");
        check(small.peek(key(2))==null && small.peek(key(1))==first,"Wrong LRU eviction");
        check(fetch(small,0,atlas)==null && small.peek(key(1))==first,"Corrupt mesh displaced a valid view");
        small.reset();
        check(small.peek(key(1))==null && fetch(small,1,atlas)!=null && uploads[0]==3,"Reload retained a stale slot");

        var gpu = new ItemModels("1.20.1",store,Runnable::run,1024*1024,1);
        for (int i=4; i<=20; i++) {
            store.write(key(i),model(i,128));
            var slot = fetch(gpu,i,atlas).slots[0];
            check(slot.index == (i-4)%16 && slot.u(0)>0 && slot.u(1)<1 && slot.v(0)>0 && slot.v(1)<1,"Sprite slot");
        }
        check(gpu.peek(key(4))==null && gpu.peek(key(5))!=null,"GPU budget or slot reclamation");
        var layers = new ItemMesh.Builder(false);
        for (int alpha : new int[]{120,0,255}) {
            int index = layers.argbSprite(new Object(),1,1,new int[]{alpha<<24 | 0x336699});
            layers.face(index,new float[]{0,0,0,0,0, 1,0,0,1,0, 1,1,0,1,1, 0,1,0,0,1},-1);
        }
        store.write(key(21),layers.build());
        gpu.reset();
        var mixed = fetch(gpu,21,(page,x,y,s) -> check(s.rgba()[0]==0x33 && (s.rgba()[2]&255)==0x99,"Legacy ARGB order"));
        check(!mixed.mesh.gui3d && mixed.slots[mixed.mesh.faces[0].sprite].layer==ItemModels.Layer.SOLID
            && mixed.slots[mixed.mesh.faces[1].sprite].layer==ItemModels.Layer.CUTOUT
            && mixed.slots[mixed.mesh.faces[2].sprite].layer==ItemModels.Layer.TRANSLUCENT,"Item material order");
        gpu.reset();
        check(fetch(gpu,21,(page,x,y,s)->{if (x>0) throw new IllegalStateException("expected test upload failure");})==null,
            "Partially uploaded mesh visible");
        check(fetch(gpu,1,atlas).slots[0].index==0,"Upload failure leaked a slot");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("nexus-items").toRealPath();
        try {
            var store = new ItemModelStore(new ItemIconStore(dir));
            codec(store,dir);
            extendedUvs(store);
            cache(store);
        } finally {
            TestFiles.deleteTree(dir);
        }
        System.out.println("PASS static item mesh codec, transforms, alpha, deduplication, LRU, reload and failure recovery");
    }
}
