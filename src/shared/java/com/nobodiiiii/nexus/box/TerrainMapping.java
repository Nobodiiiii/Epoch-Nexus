package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.CompatibilityRules;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.nobodiiiii.nexus.bridge.MigrationRules.*;

/** Pair-scoped, immutable mapping generation. No native state or mod protocol is serialized here. */
public final class TerrainMapping<T> {
    private static final com.google.gson.Gson JSON = new com.google.gson.Gson();
    private static final int MAGIC = 0x4e585203, MAX_HEADER = 1 << 20;
    private static final String PREVIEW = "migration-preview.json", REPORT = "migration-report.json";

    public record Source(Environment from, String target, MigrationRules rules, MigrationImpact.Loss loss) {
        public boolean accepts(String block) {
            return block != null && (block.startsWith("minecraft:") || rules.declared(from.version(),target,block));
        }

        public byte[] header() throws IOException { return header(loss); }

        public byte[] header(MigrationImpact.Loss discard) throws IOException {
            var data = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(data)) {
                out.writeInt(MAGIC);
                out.writeUTF(rules.fingerprint());
                out.writeUTF(from.version());
                out.writeUTF(from.loader());
                out.writeUTF(from.registry());
                out.writeUTF(target);
                out.writeInt(discard.blocks());
                out.writeInt(discard.blockEntities());
                out.writeInt(discard.blockTicks());
                out.writeInt(discard.fluidTicks());
                out.writeUTF(discard.hash());
                out.writeInt(from.mods().size());
                for (var pair : from.mods().entrySet()) {
                    out.writeUTF(pair.getKey());
                    out.writeUTF(pair.getValue());
                }
            }
            if (data.size() > MAX_HEADER) throw new BoxMigration.Declined("迁移注册表清单超限");
            return data.toByteArray();
        }
    }

    private final Source source;
    private final Environment target;
    private final MigrationRules.Resolver<T> resolver;
    private final MigrationImpact decisions = new MigrationImpact();
    private final Map<String,Integer> hits = new TreeMap<>(), losses = new TreeMap<>(), reasons = new TreeMap<>();
    private final int[] counts = new int[Outcome.values().length];
    private final List<Map<String,Object>> examples = new ArrayList<>();

    private TerrainMapping(Source source,Environment target,Registry<T> registry) {
        this.source = source;
        this.target = target;
        this.resolver = source.rules.bind(source.from,target,registry);
    }

    private static Path binding(Path world) throws IOException {
        Path path = world.resolve("nexus").resolve("terrain-rules.json");
        if (!AtomicFiles.inside(path,world)) throw new IOException("迁移规则绑定路径无效");
        return path;
    }

    public static MigrationRules validate() throws IOException {
        return CompatibilityRules.reload(CompatibilityRules.directory()).migrations;
    }

    public static void bind(Path world,MigrationRules rules) throws IOException {
        var pin=AtomicFiles.objectOf("schema",2,"sha256",rules.fingerprint(),"packs",JSON.toJsonTree(rules.packs()));
        var live=LiveMount.world(world);
        if (live==null) AtomicFiles.atomicJson(binding(world),pin);
        else {
            live.metadata(MountRecords.Slot.RULES,pin);
            live.stage(binding(world),pin.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static MigrationRules policy(Path world) throws IOException {
        var rules = validate();
        Path pin = binding(world);
        var live=LiveMount.world(world);
        var stored=live!=null ? live.metadata(MountRecords.Slot.RULES) : Files.exists(pin) ? AtomicFiles.readObject(pin) : null;
        if (stored!=null && !rules.fingerprint().equals(BoxJson.string(stored.get("sha256"))))
            throw new BoxMigration.Declined("存档绑定的迁移规则已变化，请检查配置后使用 /epoch_nexus mapping reload");
        return rules;
    }

    public static Source source(Path world,Environment from,String to) throws IOException {
        if (from.version().equals(to)) throw new IOException("迁移两端使用同一游戏版本");
        GameVersion.require(to);
        return new Source(from,to,policy(world),MigrationImpact.Loss.EMPTY);
    }

    private static Source parse(byte[] header,MigrationRules rules) throws IOException {
        if (header.length > MAX_HEADER) throw new IOException("迁移头超限");
        try (var in = new DataInputStream(new ByteArrayInputStream(header))) {
            if (in.readInt() != MAGIC) throw new IOException("无效迁移头");
            String fingerprint = in.readUTF();
            if (!fingerprint.matches("[a-f0-9]{64}")) throw new IOException("无效规则摘要");
            if (rules != null && !fingerprint.equals(rules.fingerprint()))
                throw new BoxMigration.Declined("两端迁移规则不一致，请核对整合包");
            String version = in.readUTF(), loader = in.readUTF(), registry = in.readUTF(), to = in.readUTF();
            GameVersion.require(to);
            var loss = new MigrationImpact.Loss(in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readUTF());
            int n = in.readInt();
            if (n < 0 || n > 10000) throw new IOException("无效模组版本清单");
            var mods = new TreeMap<String,String>();
            for (int i=0; i<n; i++) {
                String mod = in.readUTF(), revision = in.readUTF();
                if (mod.isEmpty() || mod.length() > 256 || revision.length() > 1024 || mods.put(mod,revision) != null)
                    throw new IOException("无效模组版本项");
            }
            if (in.read() != -1 || version.equals(to)) throw new IOException("迁移头不完整或方向无效");
            return new Source(new Environment(version,loader,mods,registry),to,rules,loss);
        } catch (IllegalArgumentException bad) { throw new IOException("无效的迁移版本",bad); }
    }

    public static void verify(Path world,byte[] header,Environment from,String target) throws IOException {
        verify(header,from,target,policy(world));
    }

    /** After a durable target receipt the source only validates its own
     * registry and the sealed payload. Never remap it with newly edited packs. */
    public static void verifySource(BoxMigration.Side side,byte[] header,Environment from,String target) throws IOException {
        verify(header,from,target,BoxMigration.destinationSaved(side) ? null : policy(side.mainWorld()));
    }

    private static void verify(byte[] header,Environment from,String target,MigrationRules policy) throws IOException {
        var sealed = parse(header,policy);
        if (!sealed.from.equals(from) || !sealed.target.equals(target))
            throw new IOException("原端注册信息与暂存数据不符");
    }

    public String targetStamp() {
        return target.version() + " " + target.loader() + " " + target.registry() + " " + new TreeMap<>(target.mods());
    }

    public static <T> TerrainMapping<T> receiver(Path world,byte[] header,String from,Environment target,Registry<T> registry) throws IOException {
        var sealed = parse(header,policy(world));
        if (!sealed.from.version().equals(from) || !sealed.target.equals(target.version()))
            throw new IOException("迁移方向与原生参与方不符");
        return new TerrainMapping<>(sealed,target,registry);
    }

    public int[] frequencies(MigrationGrid.Page page,int[] words,int size,java.util.function.IntPredicate skipped) throws IOException {
        var counts = TerrainPages.frequencies(words,size,page.offset(),skipped);
        decisions.page(page,words);
        return counts;
    }

    private boolean exactOnly;

    /** Opt in before decoding any page. Even configured lossy rules cannot turn an
     * existing material into another item or grant a hole inside a strict work area. */
    public TerrainMapping<T> forArea(com.nobodiiiii.nexus.zone.ZoneBounds area) {
        exactOnly = area.takesMaterials();
        return this;
    }

    public T resolve(State original,State canonical,int frequency) throws IOException {
        if (frequency < 0 || frequency > TerrainPages.SIZE) throw new IOException("未使用或无效的迁移调色板条目");
        if (original.meta() >= 0 && !GameVersion.supports(source.from.version(),GameVersion.Feature.LEGACY_LEVEL_DATA))
            throw new IOException("现代版本的状态不能携带旧版 metadata");
        if (!source.accepts(original.block())) throw new IOException("未声明的模组方块 " + original.block());
        Decision<T> decision = resolver.resolve(original,canonical);
        if (exactOnly && decision.outcome() != Outcome.EXACT)
            decision = new Decision<>(Outcome.RETAIN,"",null,null,java.util.Set.of(),"work area requires exact state");
        decisions.state(original);
        decisions.state(canonical);
        decisions.state(decision.output());
        decisions.number(frequency);
        decisions.field(decision.outcome().name());
        decisions.field(decision.rule());
        if (frequency == 0) return decision.nativeState();
        var result = decision.outcome();
        counts[result.ordinal()] += frequency;
        if (!decision.rule().isEmpty()) hits.merge(decision.rule(),frequency,Integer::sum);
        if (!decision.reason().isEmpty()) reasons.merge(decision.reason(),frequency,Integer::sum);
        for (var loss : decision.losses()) losses.merge(loss,frequency,Integer::sum);
        if ((result == Outcome.LOSSY || result == Outcome.RETAIN) && examples.size() < 16)
            examples.add(Map.of("block",original.block(),"result",result.name(),"rule",decision.rule(),
                "target",decision.output() == null ? "" : decision.output().block(),"reason",decision.reason()));
        return decision.nativeState();
    }

    public T resolve(String name,Map<String,String> properties,String nativeName,int meta,int count) throws IOException {
        try {
            var value = new State(name,properties);
            if (meta == -1 && nativeName.isEmpty()) return resolve(value,value,count);
            if (meta < 0 || nativeName.isEmpty()) throw new IOException("旧版状态缺少注册名或 metadata");
            var original = new State(nativeName,Map.of(),meta);
            if (original.vanilla()) return resolve(original,value,count);
            if (!nativeName.equals(name) || !properties.isEmpty()) throw new IOException("模组 metadata 状态不能伪装成其他方块");
            return resolve(original,original,count);
        } catch (IllegalArgumentException bad) { throw new IOException("无效的迁移状态",bad); }
    }

    /** The preview is fully checked before the first destination write. */
    public JsonObject preview(BoxMigration.Side side,BoxMigration.Exclusions kept) throws IOException {
        var m = side.manifest();
        var volume = BoxMigration.volume(side);
        if (m.transferBounds().takesMaterials() && (!exactOnly || volume.clearCount()!=0))
            throw new BoxMigration.Declined("材料工作范围必须使用完整共同高度和无损原生映射");
        int total = 0;
        for (var page : volume.transferable().sections()) total += page.count(true);
        var loss = source.loss;
        if (loss.blocks() > volume.clearCount() || volume.clearCount() == 0 && !loss.equals(MigrationImpact.Loss.EMPTY))
            throw new IOException("清空统计超出选区");
        int moved = counts[Outcome.EXACT.ordinal()] + counts[Outcome.EQUIVALENT.ordinal()] + counts[Outcome.LOSSY.ordinal()];
        int existing = m.bounds().cells().inside(volume.area()).size() + m.aligned().inside(volume.area()).size()
            - volume.discarded(m).size();
        int retained = kept.finish().size();
        if (moved + existing + retained != total || retained < counts[Outcome.RETAIN.ordinal()])
            throw new IOException("迁移预览与保留掩码不符");
        boolean returning = BoxMigration.migration(side);
        // A new request can have a different part id and fresh terrain in the same selected volume.
        var selection = new MigrationImpact();
        selection.field(MigrationImpact.selection(volume.area()));
        selection.field(source.from.version());
        selection.field(target.version());
        selection.field(m.mainInstanceId());
        selection.field(m.targetInstanceId());
        selection.number(returning ? 1 : 0);
        var discard = new MigrationImpact();
        discard.field(selection.finish());
        discard.field(loss.hash());
        discard.number(loss.blocks());
        discard.number(loss.blockEntities());
        discard.number(loss.blockTicks());
        discard.number(loss.fluidTicks());
        var impact = new MigrationImpact();
        impact.field(discard.finish());
        impact.field(decisions.finish());
        impact.field(kept.encode());
        impact.field(source.from.registry());
        impact.field(target.registry());
        impact.field(source.rules.fingerprint());
        var report = AtomicFiles.objectOf("schema",3,"zone",m.zoneId(),"scope",m.scopeEpoch(),"revision",m.geometryRevision(),
            "impact",impact.finish(),"clearBlocks",loss.blocks(),"clearBlockEntities",loss.blockEntities(),
            "clearBlockTicks",loss.blockTicks(),"clearFluidTicks",loss.fluidTicks(),
            "returning",returning,"from",source.from.version(),"to",target.version(),
            "fromRegistry",source.from.registry(),"toRegistry",target.registry(),
            "rules",source.rules.fingerprint(),"packs",JSON.toJsonTree(source.rules.packs()),"selected",total + volume.clearCount(),
            "unchanged",existing,"exact",counts[Outcome.EXACT.ordinal()],"equivalent",counts[Outcome.EQUIVALENT.ordinal()],
            "lossy",counts[Outcome.LOSSY.ordinal()],"retained",retained,"clear",volume.clearCount(),
            "sourceProtected",retained-counts[Outcome.RETAIN.ordinal()],"hits",JSON.toJsonTree(hits),
            "losses",JSON.toJsonTree(losses),"reasons",JSON.toJsonTree(reasons),"examples",JSON.toJsonTree(examples));
        if (loss.blocks() != 0 || loss.blockEntities() != 0 || loss.blockTicks() != 0 || loss.fluidTicks() != 0)
            report.addProperty("discard", discard.finish());
        report.add("area",volume.area().writeGeometry());
        var layers = new com.google.gson.JsonArray();
        for (var part : volume.clear()) layers.add(part.writeGeometry());
        report.add("clearLayers",layers);
        var path = m.directory(side.mainWorld()).resolve(PREVIEW);
        if (!AtomicFiles.inside(path,side.mainWorld())) throw new IOException("无效迁移预览路径");
        var live=LiveMount.find(side.mainWorld(),m.zoneId());
        if (live==null) AtomicFiles.atomicJson(path,report);
        else live.metadata(MountRecords.Slot.REPORT,report);
        MappingControl.preview(side.mainWorld(),report);
        return report;
    }

    static void complete(BoxMigration.Side side,BlockBoxManifest before) throws IOException {
        var dir = before.directory(side.mainWorld());
        Path preview = dir.resolve(PREVIEW);
        var live=LiveMount.find(side.mainWorld(),before.zoneId());
        if (live==null && !Files.isRegularFile(preview)) return;
        if (!AtomicFiles.inside(preview,side.mainWorld())) throw new IOException("无效迁移报告路径");
        var report = live==null ? AtomicFiles.readObject(preview) : live.metadata(MountRecords.Slot.REPORT);
        if (report==null) return;
        if (!BoxJson.uuid(report.get("zone")).equals(before.zoneId())
            || BoxJson.number(report.get("scope")) != before.scopeEpoch()
            || BoxJson.number(report.get("revision")) != before.geometryRevision()
            || report.get("returning").getAsBoolean() != (before.state() == BlockBoxManifest.State.UNLOCKING))
            throw new IOException("迁移报告与事务不符");
        Path pin = binding(side.mainWorld());
        if (live!=null) {
            if (live.metadata(MountRecords.Slot.RULES)==null) {
                var rules=AtomicFiles.objectOf("schema",2,"sha256",BoxJson.string(report.get("rules")),"packs",report.get("packs"));
                live.metadata(MountRecords.Slot.RULES,rules);
                live.stage(pin,rules.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            live.stage(dir.resolve(REPORT),report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            MappingControl.published(side.mainWorld(),report);
            return;
        }
        if (!Files.exists(pin)) AtomicFiles.atomicJson(pin,AtomicFiles.objectOf("schema",2,
            "sha256",BoxJson.string(report.get("rules")),"packs",report.get("packs")));
        AtomicFiles.atomicJson(dir.resolve(REPORT),report);
        MappingControl.published(side.mainWorld(),report);
        Files.deleteIfExists(preview);
    }
}
