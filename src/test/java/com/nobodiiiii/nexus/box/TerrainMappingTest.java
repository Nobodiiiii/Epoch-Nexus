package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.nobodiiiii.nexus.bridge.MigrationRules.*;

public final class TerrainMappingTest {
    private static final String PACK = """
        {"schema":2,"id":"example:terrain","allowLossy":true,"rules":[
          {"id":"example:stone","mode":"fallback","safety":"lossy",
           "from":{"version":"1.20.1","block":"minecraft:deepslate"},
           "to":{"version":"1.7.10","block":"minecraft:stone","meta":0},
           "drop":{"axis":["x","y","z"]},"loss":["property.axis","block_identity"]}
        ]}
        """;

    private record Side(Path mainWorld,BlockBoxManifest manifest) implements BoxMigration.Side {
        public boolean special() { return true; }
        public boolean transfersIdle() { return true; }
        public void requireThread() {}
        public void refresh(BlockBoxManifest next) { throw new AssertionError(); }
        public GameVersion.Height mainHeight() { return GameVersion.height("1.20.1"); }
        public void saveRegion() { throw new AssertionError(); }
        public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest next) { throw new AssertionError(); }
        public void seedRegion(byte[] data,BoxMigration.Exclusions retained) { throw new AssertionError(); }
        public BoxMigration.Exclusions verifyRegion(byte[] bytes) { throw new AssertionError(); }
        public byte[] captureRegion() { throw new AssertionError(); }
        public void installRegion(byte[] bytes,BoxMigration.Installation installation) { throw new AssertionError(); }
    }
    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("mapping-report-");
        String old = System.getProperty("nexus.compatibilityDir");
        try {
            System.setProperty("nexus.compatibilityDir",root.resolve("packs").toString());
            check(root);
        } finally {
            if (old == null) System.clearProperty("nexus.compatibilityDir");
            else System.setProperty("nexus.compatibilityDir",old);
            TestFiles.deleteTree(root);
        }
        System.out.println("PASS sealed rule header, preview totals, height loss, world binding and generation mismatch");
    }
    private static void check(Path root) throws Exception {
        var file = Files.createDirectories(root.resolve("packs")).resolve("rocks.json");
        Files.writeString(file,PACK);
        var from = new Environment("1.20.1","Forge",Map.of("foo","1.2"));
        var to = new Environment("1.7.10","Forge",Map.of());
        var source = TerrainMapping.source(root,from,to.version());
        var catalog = new com.nobodiiiii.nexus.bridge.MappingCatalog(to);
        catalog.metadata("demo:granite",0b101,0b010);
        catalog.export().get(5,java.util.concurrent.TimeUnit.SECONDS);
        var exported = AtomicFiles.readObject(root.resolve("exports/1.7.10-forge.json"));
        var granite = exported.getAsJsonObject("blocks").getAsJsonObject("demo:granite");
        check(granite.getAsJsonArray("meta").size() == 2 && granite.getAsJsonArray("blockEntityMeta").size() == 1);
        check(source.accepts("minecraft:deepslate") && !source.accepts("foo:not_declared"));
        var discard = new MigrationImpact.Discard();
        discard.block(ZoneCells.pack(0,-1,0),"example:private",true);
        discard.tick(true);
        discard.tick(false);
        var header = source.header(discard.result());
        TerrainMapping.verify(root,header,from,to.version());
        var changed = new Environment(from.version(),from.loader(),from.mods(),"f".repeat(64));
        expectFailure(() -> TerrainMapping.verify(root,header,changed,to.version()));
        var mapping = TerrainMapping.receiver(root,header,from.version(),to,
            s -> s.block().equals("minecraft:stone") ? s : null);
        var block = mapping.resolve("minecraft:deepslate",Map.of("axis","x"),"",-1,3);
        check(block.meta() == 0);
        var material = TerrainMapping.receiver(root,source.header(),from.version(),to,
            s -> s.block().equals("minecraft:stone") ? s : null)
            .forArea(ZoneBounds.blockBox(0,64,0,0,64,0).asWorkArea(ZoneBounds.WorkMode.MATERIALS));
        check(material.resolve("minecraft:deepslate",Map.of("axis","x"),"",-1,1)==null);
        check(material.resolve("minecraft:stone",Map.of(),"",-1,1)!=null);
        check(mapping.resolve("minecraft:unknown",Map.of(),"",-1,1) == null);
        var area = ZoneBounds.blockBox(0,-2,0,0,4,0).forNativePair(from.version(),to.version());
        var manifest = new BlockBoxManifest(UUID.randomUUID(),area,"host","peer",to.version(),
            BlockBoxManifest.State.CREATING,1,1);
        var side = new Side(root,manifest);
        var retained = new BoxMigration.Exclusions(manifest);
        retained.preserve(ZoneCells.pack(0,3,0),"private");
        retained.preserve(ZoneCells.pack(0,4,0),"unknown");
        MappingControl.run(root,from.version(),null,"preview");
        check(MappingControl.pending(root));
        try { mapping.preview(side,retained); throw new AssertionError("dry run continued"); }
        catch (BoxMigration.Preview expected) { check(expected.getMessage().contains("有损 3")); }
        check(MappingControl.run(root,from.version(),null,"report preview").contains("高度清空 2"));
        check(!Files.exists(root.resolve("nexus/terrain-rules.json")));
        MappingControl.consumed(root);
        var reviewed = mapping.preview(side,retained);
        check(reviewed.get("clearBlocks").getAsInt() == 1 && reviewed.get("clearBlockEntities").getAsInt() == 1
            && reviewed.get("clearBlockTicks").getAsInt() == 1 && reviewed.get("clearFluidTicks").getAsInt() == 1);
        check(!reviewed.toString().contains("example:private"));
        var first = new MigrationImpact();
        var other = new MigrationImpact();
        var page = MigrationGrid.of(area).pages().get(0);
        first.page(page,new int[]{0,1<<12,0,0,0});
        other.page(page,new int[]{1<<12,0,0,0,0});
        check(!first.finish().equals(other.finish()));
        check(MigrationImpact.selection(area).equals(MigrationImpact.selection(area.identified(UUID.randomUUID(),false))));
        var switched = new BoxMigration.Exclusions(manifest);
        switched.preserve(ZoneCells.pack(0,2,0),"private");
        switched.preserve(ZoneCells.pack(0,4,0),"unknown");
        try { mapping.preview(side,switched); throw new AssertionError("wrong positions accepted"); }
        catch (BoxMigration.Preview expected) { check(expected.getMessage().contains("已变化")); }
        check(!mapping.preview(side,switched).get("impact").equals(reviewed.get("impact")));
        MappingControl.run(root,from.version(),null,"preview off");
        var report = mapping.preview(side,retained);
        check(report.get("lossy").getAsInt() == 3 && report.get("retained").getAsInt() == 2);
        check(report.get("sourceProtected").getAsInt() == 1 && report.get("clear").getAsInt() == 2);
        check(report.get("selected").getAsInt() == 7 && report.getAsJsonObject("hits").get("example:stone").getAsInt() == 3);
        expectFailure(() -> TerrainMapping.receiver(root,header,"1.16.5",to,s -> s));
        expectFailure(() -> TerrainMapping.receiver(root,Arrays.copyOf(header,header.length-1),from.version(),to,s -> s));
        Files.writeString(file,PACK.replace("true","false"));
        expectFailure(() -> TerrainMapping.receiver(root,header,from.version(),to,s -> s));
        expectFailure(() -> TerrainMapping.verifySource(side,header,from,to.version()));
        var receipt = manifest.directory(root).resolve("create-box.ready");
        Files.writeString(receipt,"receipt presence fixture");
        TerrainMapping.verifySource(side,header,from,to.version());
        expectFailure(() -> TerrainMapping.verifySource(side,header,changed,to.version()));
        Files.delete(receipt);
        TerrainMapping.complete(side,manifest);
        check(MappingControl.run(root,from.version(),null,"report").contains("原位保留 2"));
        check(MappingControl.run(root,from.version(),manifest.activate(retained.finish()),"inspect 0 3 0")
            .contains("玩家 1.7.10  方块 1.20.1  原位保留"));
        check(AtomicFiles.readObject(manifest.directory(root).resolve("migration-report.json")).equals(report));
        expectFailure(() -> TerrainMapping.source(root,from,to.version()));
        expectFailure(() -> MappingControl.run(root,from.version(),manifest,"reload"));
        MappingControl.run(root,from.version(),null,"reload");
        var second = TerrainMapping.source(root,from,to.version());
        check(!Arrays.equals(header,second.header()));
        check(TerrainPages.frequencies(new int[]{0,1<<12,1<<12,0},2,4,i -> i == 4)[0] == 1);
    }
    private interface Attempt { void run() throws IOException; }
    private static void expectFailure(Attempt attempt) {
        try { attempt.run(); throw new AssertionError("accepted invalid generation"); }
        catch (IOException expected) { /* no target writes */ }
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
