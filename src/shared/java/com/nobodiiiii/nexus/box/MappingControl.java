package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.CompatibilityRules;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Owner-only controls serialized with zone operations on the host coordinator. */
public final class MappingControl {
    public static final String PREVIEW_LABEL = "预览完成，未写入地形。";
    private static final String REQUEST = "mapping-preview-request.json";
    private static final String CHECKED = "mapping-preview-impact.json";
    private static final String PREVIEW = "mapping-preview.json";
    private static final String REPORT = "mapping-report.json";

    private static Path file(Path world,String name) throws IOException {
        var path = world.resolve("nexus").resolve(name);
        if (!AtomicFiles.inside(path,world)) throw new IOException("规则文件超出当前存档范围");
        return path;
    }

    public static boolean reportOnly(String line) {
        String[] args = line.trim().split("\\s+");
        return args[0].equals("report") && (args.length == 1 || args.length == 2 && args[1].equals("preview"));
    }

    public static String run(Path world,String version,BlockBoxManifest current,String line) throws IOException {
        String[] args = line.trim().split("\\s+");
        String op = args[0];
        boolean migrating = current != null && (current.state() == BlockBoxManifest.State.CREATING
            || current.state() == BlockBoxManifest.State.UNLOCKING);
        if (args.length == 1 && (op.equals("validate") || op.equals("reload"))) {
            if (migrating && op.equals("reload")) throw new IOException("等待当前迁移结束后再绑定规则");
            var checked = TerrainMapping.validate();
            if (op.equals("reload")) TerrainMapping.bind(world,checked);
            return (op.equals("reload") ? "已为当前存档绑定规则 " : "规则校验通过 ") + checked.fingerprint().substring(0,16)
                + "  " + checked.packs().size() + " 个迁移包\n" + CompatibilityRules.directory();
        }
        if (op.equals("preview") && (args.length == 1 || args.length == 2 && args[1].equals("off"))) {
            if (migrating) throw new IOException("正在迁移，不能更改预览选项");
            var request = file(world,REQUEST);
            if (args.length == 2) {
                Files.deleteIfExists(request);
                var check = file(world,CHECKED);
                // A return still requires confirmation of the actual height loss.
                var previous = Files.isRegularFile(check) ? AtomicFiles.readObject(check) : null;
                if (previous != null && previous.has("discard"))
                    AtomicFiles.atomicJson(check,AtomicFiles.objectOf("discard",previous.get("discard")));
                else Files.deleteIfExists(check);
                return "已关闭完整迁移预览。建区时将直接清空目标建造高度外的内容。";
            }
            AtomicFiles.atomicJson(request,AtomicFiles.objectOf("request",UUID.randomUUID()));
            return "下一次划区或迁回只预览地形变更。使用 /epoch_nexus mapping preview off 可取消。";
        }
        if (op.equals("report") && (args.length == 1 || args.length == 2 && args[1].equals("preview"))) {
            var path = file(world,args.length == 2 ? PREVIEW : REPORT);
            var live=LiveMount.world(world);
            if (live!=null && args.length==1) {
                var latest=live.local(path);
                if (latest!=null) return summary(LiveMount.json(latest))+"\n"+path;
            }
            if (!Files.isRegularFile(path)) throw new IOException("没有对应的迁移报告");
            return summary(AtomicFiles.readObject(path)) + "\n" + path;
        }
        if (op.equals("inspect") && args.length == 4) {
            try {
                int x = Integer.parseInt(args[1]), y = Integer.parseInt(args[2]), z = Integer.parseInt(args[3]);
                long p = ZoneCells.pack(x,y,z);
                if (current == null || current.state() == BlockBoxManifest.State.ARCHIVED) return "原生主世界 " + version;
                if (migrating) throw new IOException("此时区正在迁移，写权尚未发布");
                if (Files.exists(world.resolve("nexus/main-binding.json"))) {
                    var atlas = OwnerAtlas.load(world);
                    int player = atlas.player(x,y,z), writer = atlas.block(x,y,z);
                    boolean ready = atlas.route(OwnerAtlas.Use.BLOCK,x,y,z,atlas.members(),atlas.revision()) != OwnerAtlas.UNAVAILABLE;
                    return x + " " + y + " " + z + "  玩家 " + atlas.owner(player).version()
                        + "  方块 " + atlas.owner(writer).version() + "  " + atlas.origin(x,y,z)
                        + "  实例 " + atlas.owner(writer).instance() + "  槽位 " + writer
                        + (ready ? "" : "（当前不可写）") + "  修订 " + current.layoutRevision();
                }
                var b = current.bounds();
                String owner = b.ownsBlock(x,y,z) ? current.targetVersion() : version;
                String space = b.playerSpace().ownsBlock(x,y,z) ? current.targetVersion() : version;
                String source = b.retained().contains(p) ? "原位保留" : current.claimed(p) ? "手动放置"
                    : !owner.equals(space) ? "工作范围" : "区域默认";
                return x + " " + y + " " + z + "  玩家 " + space + "  方块 " + owner + "  " + source
                    + "  修订 " + current.layoutRevision();
            } catch (IllegalArgumentException bad) { throw new IOException("请输入有效方块坐标",bad); }
        }
        throw new IOException("/epoch_nexus mapping validate | reload | preview [off] | report [preview] | inspect X Y Z");
    }

    static void preview(Path world,JsonObject report) throws IOException {
        var check = file(world,CHECKED);
        boolean requested = pending(world);
        var previous = Files.isRegularFile(check) ? AtomicFiles.readObject(check) : null;
        boolean fullReview = requested || previous != null && previous.has("fullImpact");
        boolean returning = report.get("returning").getAsBoolean();
        // Only an explicit mapping preview can pause creation. A pending return review cannot.
        if (!fullReview && !returning) return;
        String key = fullReview ? "fullImpact" : "returnImpact";
        boolean destructive = report.has("discard");
        if (!requested) {
            if (previous != null && previous.has(key)) {
                if (report.get("impact").equals(previous.get(key))) return;
            } else if (!destructive || previous != null && report.get("discard").equals(previous.get("discard"))) return;
        }
        AtomicFiles.atomicJson(file(world,PREVIEW),report);
        var review = AtomicFiles.objectOf(key,report.get("impact"));
        if (returning && destructive) review.add("discard",report.get("discard"));
        AtomicFiles.atomicJson(check, review);
        String label = PREVIEW_LABEL;
        if (!requested && previous != null) label += "选区或迁移结果已变化，请核对更新后的预览再提交。";
        if (destructive) label += "迁移会清空共同高度以外的内容，确认后再次提交同一选区。";
        throw new BoxMigration.Preview(label + "\n" + summary(report));
    }

    public static boolean pending(Path world) throws IOException { return Files.isRegularFile(file(world,REQUEST)); }
    static void consumed(Path world) throws IOException { Files.deleteIfExists(file(world,REQUEST)); }
    static void published(Path world,JsonObject report) throws IOException {
        var live=LiveMount.world(world);
        if (live==null) {
            AtomicFiles.atomicJson(file(world,REPORT),report);
        } else {
            live.stage(file(world,REPORT),report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        // Like REQUEST, this command marker is read directly by either process before the next native save.
        Files.deleteIfExists(file(world,CHECKED));
    }

    static String summary(JsonObject report) {
        return report.get("from").getAsString() + " → " + report.get("to").getAsString()
            + "  精确 " + report.get("exact").getAsInt() + "  等价 " + report.get("equivalent").getAsInt()
            + "  有损 " + report.get("lossy").getAsInt() + "  原位保留 " + report.get("retained").getAsInt()
            + "  已有归属 " + report.get("unchanged").getAsInt() + "  高度清空 " + report.get("clear").getAsInt()
            + (report.get("clear").getAsInt() == 0 ? "" : "（非空气 " + report.get("clearBlocks").getAsInt()
                + "，方块实体 " + report.get("clearBlockEntities").getAsInt() + "，方块刻 " + report.get("clearBlockTicks").getAsInt()
                + "，流体刻 " + report.get("clearFluidTicks").getAsInt() + "）");
    }
    private MappingControl() {}
}
