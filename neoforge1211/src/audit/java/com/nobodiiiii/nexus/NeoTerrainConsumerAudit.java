package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainPage;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.util.*;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** Optional dependency audit only. Exercise the installed reader against the same hook entry
 * as the section transformer. Inspect the native physics update contract without loading JNI. */
final class NeoTerrainConsumerAudit {
    private static final String PACKAGE="dev.ryanhcode.sable.";

    private static final class ReadSection extends LevelChunkSection {
        private ReadSection() { super(null,null); }
        @Override public BlockState getBlockState(int x,int y,int z) {
            var state=ModernTerrain.sectionBlock(this,x,y,z);
            return state!=null ? state : Blocks.DIRT.defaultBlockState();
        }
        @Override public boolean hasOnlyAir() { return ModernTerrain.sectionEmpty(this)==1; }
    }

    private static void set(Class<?> type,Object target,String field,Object value) throws Exception {
        var f=type.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target,value);
    }

    static void verify() throws Exception {
        var accelerator=Class.forName(PACKAGE+"util.LevelAccelerator");
        var reader=NativeTerrainFixture.allocate(accelerator);
        set(accelerator,reader,"minBuildHeight",-64);
        set(accelerator,reader,"maxBuildHeight",320);
        set(accelerator,reader,"minSection",-4);
        var read=accelerator.getMethod("getBlockState",LevelChunk.class,BlockPos.class);
        var world=(ServerLevel)NativeTerrainFixture.allocate(ServerLevel.class);
        var chunk=(LevelChunk)NativeTerrainFixture.allocate(LevelChunk.class);
        var sections=new LevelChunkSection[24];
        var storage=sections[8]=(LevelChunkSection)NativeTerrainFixture.allocate(ReadSection.class);
        set(ChunkAccess.class,chunk,"sections",sections);
        var at=new BlockPos(4,64,5);
        var area=ZoneBounds.blockBox(0,64,0,15,79,15).onPlot(UUID.randomUUID());
        var manifest=new BlockBoxManifest(UUID.randomUUID(),area,"here","there","1.20.1",BlockBoxManifest.State.ACTIVE,1,1);
        try (var fixture=new NativeTerrainFixture(ModernTerrain.class,ServerLevel.class,world,false,manifest)) {
            fixture.state.sections.bind(new ChunkKey(0,0),4,storage,null);
            var solid=new TerrainCell.State("minecraft:stone",Map.of());
            boolean[] present={true};
            var owner=new TerrainView(new TerrainView.Source() {
                public boolean loaded(Section section) { return true; }
                public TerrainPage.Reader base(Section section) {
                    return i -> present[0] && i==(5<<4|4) ? solid : TerrainCell.AIR_STATE;
                }
                public TerrainCell sample(int x,int y,int z) { throw new AssertionError("Unexpected active sampling"); }
            },true,area,1);
            owner.loaded(0,0,4,5);
            var queue=new ArrayDeque<byte[]>();
            for (int pass=0;pass<3;pass++) {
                present[0]=pass!=1;
                if (pass!=0) owner.changed(4,64,5);
                owner.tick(() -> null,queue::offer,List.of());
                fixture.state.view.tick(queue::poll,p -> { throw new AssertionError("Unknown first read"); },List.of());
                var scope=ZoneWorld.enter(world);
                try {
                    assert storage.hasOnlyAir()!=present[0];
                    var block=(BlockState)read.invoke(reader,chunk,at);
                    assert block.is(present[0] ? Blocks.STONE : Blocks.AIR);
                    if (pass!=0) assert fixture.state.touchesPath(4,64,5);
                } finally { ZoneWorld.exit(scope); }
                assert ((BlockState)read.invoke(reader,chunk,at)).is(Blocks.DIRT);
            }
            assert fixture.state.view.pages()==0;
        }
        System.out.println("PASS installed Sable LevelAccelerator, scoped first read, removal and replacement, unchanged raw section");
        inspect(accelerator);
    }

    private static ClassNode parse(byte[] data) {
        var node=new ClassNode();
        new ClassReader(data).accept(node,ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    private static boolean calls(ClassNode node,String method,String owner,String name) {
        for (var m : node.methods) if (m.name.contains(method)) for (var instruction : m.instructions)
            if (instruction instanceof MethodInsnNode call && call.owner.endsWith("/"+owner) && call.name.equals(name)) return true;
        return false;
    }

    private static void inspect(Class<?> source) throws Exception {
        try (var jar=new ZipFile(new java.io.File(source.getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            var mixin=jar.getEntry("dev/ryanhcode/sable/mixin/plot/LevelChunkMixin.class");
            assert calls(parse(jar.getInputStream(mixin).readAllBytes()),"setBlockState","SableCommonEvents","handleBlockChange");
            var backend=jar.stream().filter(e -> e.getName().contains("sable_rapier") && e.getName().endsWith(".jar")).findFirst().orElseThrow();
            try (var nested=new ZipInputStream(jar.getInputStream(backend))) {
                for (var entry=nested.getNextEntry();entry!=null;entry=nested.getNextEntry()) {
                    if (!entry.getName().endsWith("/RapierPhysicsPipeline.class")) continue;
                    var node=parse(nested.readAllBytes());
                    assert calls(node,"handleChunkSectionAddition","LevelChunkSection","hasOnlyAir");
                    assert calls(node,"handleChunkSectionAddition","LevelAccelerator","getBlockState");
                    assert calls(node,"handleChunkSectionAddition","Rapier3D","addChunk");
                    assert calls(node,"handleBlockChange","Rapier3D","changeBlock");
                    System.out.println("LIMIT Rapier uses a separate native write path to update existing colliders. No physical collision refresh asserted.");
                    return;
                }
            }
            throw new IOException("No physics pipeline in the selected Sable release");
        }
    }
    private NeoTerrainConsumerAudit() {}
}
