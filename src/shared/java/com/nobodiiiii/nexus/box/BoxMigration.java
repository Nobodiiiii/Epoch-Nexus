package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import com.nobodiiiii.nexus.bridge.GameVersion;
import java.util.HexFormat;
import com.nobodiiiii.nexus.box.MountRecords.Slot;

/** One-shot transfer. Only the destination installs terrain, before issuing its in-memory receipt. */
public final class BoxMigration {
    private static final int MAX_TRANSFER_BYTES = 64 << 20;
    private BoxMigration() {}

    /** A refusal is issued only before installation starts. An I/O or save failure is never a refusal. */
    public static final class Declined extends IOException {
        private final boolean local;
        public Declined(String detail) { this(detail,false); }
        private Declined(String detail,boolean local) { super(detail); this.local=local; }
        public static Declined local(String detail) { return new Declined(detail,true); }
    }
    /** A transient condition observed by the native adapter. Poll at the usual mount cadence. */
    public static final class Pending extends IOException {
        public Pending(String detail) { super(detail); }
        public Pending(String detail,Throwable cause) { super(detail,cause); }
    }
    private static final String LOCAL = "NEXUS_LOCAL\n";
    public static final String PREVIEW = "NEXUS_PREVIEW\n";
    public static final class Preview extends IOException {
        public Preview(String detail) { super(detail); }
    }

    @FunctionalInterface public interface DropCheck {
        void validate(ZoneBounds after,long revision) throws IOException;
    }

    public interface Side {
        BlockBoxManifest manifest();
        Path mainWorld();
        boolean special();
        boolean transfersIdle();
        default VirtualPorts<?> editPorts() { return null; }
        default boolean migrationReady() throws Declined { return true; }
        default String drainForEdit() throws IOException { return transfersIdle() ? null : "仍有在途转运"; }
        default boolean saving() { return false; }
        void requireThread();
        void refresh(BlockBoxManifest value);
        byte[] captureRegion() throws IOException;
        Exclusions verifyRegion(byte[] data) throws IOException;
        void installRegion(byte[] data, Installation installation) throws IOException;
        GameVersion.Height mainHeight();
        void retireRegion(Exclusions excluded, BlockBoxManifest after) throws IOException;
        void seedRegion(byte[] data, Exclusions retained) throws IOException;
        void saveRegion() throws IOException;
        default void saveCheckpoint() throws IOException { saveRegion(); }
        default DropCheck checkDrops(ZoneBounds area) throws IOException { return null; }
        default void departDrops(ZoneBounds area, ZoneBounds after, long revision) throws IOException {}
        default void receiveDrops(ZoneBounds after, long revision) throws IOException {}
    }

    /** The same mask covers whole columns, selected sections and both directions.
     * It never contains private data or a second copy of a resident block. */
    public static final class Exclusions {
        private final BlockBoxManifest manifest;
        private final ZoneBounds area;
        private ZoneCells.Builder kept = new ZoneCells.Builder();

        public Exclusions(BlockBoxManifest manifest) {
            this.manifest = manifest;
            this.area = manifest.transferBounds();
        }

        public boolean skips(long position) {
            return manifest.claimed(position) || kept.contains(position);
        }

        public String encode() { return kept.build().encode(); }
        public byte[] bytes() { return Base64.getDecoder().decode(encode()); }

        public void requireAll(Exclusions original) throws IOException {
            if (!original.kept.build().subsetOf(kept.build())) throw new IOException("回执遗漏了源端保留方块");
        }

        /** The host supplies the cells that can keep the space alive. An empty
         * mask means every candidate lies outside the shared build height. */
        public void requireRemainder(byte[] bytes) throws IOException {
            if (manifest.state() != BlockBoxManifest.State.CREATING || area.plotId() == null
                    || bytes.length > ZoneCells.MAX_BINARY_BYTES) throw new IOException("移动空间保留条件无效");
            ZoneCells required;
            try { required = ZoneCells.decode(Base64.getEncoder().encodeToString(bytes)); }
            catch (IllegalArgumentException invalid) { throw new IOException("移动空间保留条件无法解码", invalid); }
            if (!required.coveredBy(area)) throw new IOException("移动空间保留条件超出划区范围");
            if (!kept.build().overlaps(required))
                throw new Declined("本次迁移会清空移动空间或移走全部质量，请在原空间保留有质量的方块");
        }

        public void preserve(long position, String name) throws IOException {
            int x = ZoneCells.x(position), y = ZoneCells.y(position), z = ZoneCells.z(position);
            if (manifest.state() != BlockBoxManifest.State.CREATING && manifest.state() != BlockBoxManifest.State.UNLOCKING
                    || !area.spatial().owns(x,y,z) || manifest.claimed(position))
                throw new IOException("不能在本次迁移范围外或已有归属上保留方块 " + name);
            if (manifest.state() == BlockBoxManifest.State.CREATING && area.takesMaterials())
                throw BlockOperation.conflict(position, name);
            kept.set(position,true);
        }

        public void read(byte[] bytes) throws IOException {
            if (bytes.length > (1 << 20)) throw new IOException("保留方块数据超限");
            read(Base64.getEncoder().encodeToString(bytes));
        }

        public void read(String encoded) throws IOException {
            if (encoded == null || encoded.isEmpty()) return;
            ZoneCells cells;
            try { cells = ZoneCells.decode(encoded); }
            catch (IllegalArgumentException invalid) { throw new IOException("保留方块数据无效", invalid); }
            if (!cells.coveredBy(area) || cells.overlaps(manifest.bounds().cells()) || cells.overlaps(manifest.aligned()))
                throw new IOException("保留方块超出划区范围或与已有归属重叠");
            if (manifest.state() == BlockBoxManifest.State.CREATING && area.takesMaterials() && !cells.isEmpty())
                throw BlockOperation.conflict(cells.positions()[0], "接管批次包含保留格");
            kept = new ZoneCells.Builder(kept.build().union(cells));
        }

        public ZoneCells finish() { return kept.build(); }
    }

    public static MigrationVolume volume(Side side) {
        var main = side.mainHeight();
        var guest = GameVersion.height(side.manifest().targetVersion());
        return migration(side) ? MigrationVolume.plan(side.manifest(),guest,main)
            : MigrationVolume.plan(side.manifest(),main,guest);
    }

    private static BlockBoxManifest result(Side side, Exclusions excluded) throws IOException {
        var m = side.manifest();
        var v = volume(side);
        var kept = excluded.finish();
        for (var key : kept.sections()) if (!v.common().includes(key.y()))
            throw new IOException("目标版本高度外不能保留方块");
        return migration(side) ? m.returned(kept,v.discarded(m)) : m.activate(kept);
    }

    @FunctionalInterface public interface Position<P> { P create(int x, int y, int z); }

    public static <P> MigrationGrid.Positions<P> positions(ZoneBounds box, Position<P> factory) {
        return MigrationGrid.of(box).positions(factory);
    }

    public static <P> MigrationGrid.Positions<P> positions(ZoneBounds box, int floor, int ceiling, Position<P> factory) {
        return MigrationGrid.of(box,floor,ceiling).positions(factory);
    }

    public static boolean advance(Side side, boolean prepared) throws IOException {
        side.requireThread();
        var phase = side.manifest().state();
        if (phase != BlockBoxManifest.State.CREATING && phase != BlockBoxManifest.State.UNLOCKING) return false;
        refresh(side);
        if (phase != side.manifest().state()) return false;
        boolean source = side.special() == (phase == BlockBoxManifest.State.UNLOCKING);
        if (!refusal(side).isEmpty()) return false;
        var mount=live(side);
        boolean proposed=mount!=null && mount.records.size(Slot.DROP_CHECK)>Slot.PERMIT.limit;
        try {
            if (!side.migrationReady()) return prepared;
            if (!prepared || proposed) {
                if (proposed) {
                    if (!source) return false;
                    approveDepartures(side,mount);
                } else if (source) seal(side);
                else {
                    if (waitingForSource(side)) return false;
                    receive(side);
                }
            }
        } catch (AwaitingDrops pending) {
            return false;
        } catch (Preview preview) {
            if (source || installing(side)) throw new IOException("预览须在目标写入前结束");
            refusalFile(side).publish((PREVIEW + preview.getMessage()).getBytes(StandardCharsets.UTF_8));
            return false;
        } catch (Declined rejected) {
            // Only a refusal receipt lets the coordinator restore the previous
            // projection. An outstanding install permit must still be resumed.
            if (installing(side)) throw rejected;
            var detail=(rejected.local ? LOCAL : "")+rejected.getMessage();
            refusalFile(side).publish(detail.getBytes(StandardCharsets.UTF_8));
            return false;
        }
        if (destinationSaved(side)) {
            if (!side.special()) finish(side);
            else if (source) clearReturned(side);
        }
        return side.manifest().state() == phase;
    }

    static boolean returningGenerated(BlockBoxManifest manifest) {
        var change=manifest.change();
        return manifest.state()==BlockBoxManifest.State.UNLOCKING && change!=null && change.isGeneratedPart()
            && manifest.bounds().generated().contains(change.minChunkX,change.minChunkZ);
    }

    /** Check restored chunk pages as well as those resident during RegionEdit.
     * An existing installation permit still forbids withdrawal on failure. */
    private static void requireFreePorts(Side side,boolean preflight) throws Declined {
        var ports=side.editPorts();
        if (ports==null) return;
        var layout=side.manifest();
        var custody=ports.editCustody(VirtualPorts.EditArea.of(layout.change()));
        if (custody==VirtualPorts.Custody.NONE) return;
        String reason="迁移涉及尚未取回的跨版本接口余额";
        if (preflight && custody==VirtualPorts.Custody.AFFECTED && returningGenerated(layout) && !installing(side))
            throw Declined.local(reason);
        throw new Declined(reason);
    }

    /** Preserve the first sealed batch through retries in this session. */
    public static void seal(Side source) throws IOException {
        refresh(source);
        requireFreePorts(source,true);
        Batch stage = transferFile(source);
        if (stage.present()) {
            source.verifyRegion(stage.read());
            return;
        }
        byte[] compressed = source.captureRegion();
        if (compressed.length > MAX_TRANSFER_BYTES) throw new Declined("一次性原生搬迁超出暂存预算，请缩小选区");
        var mount=live(source);
        if (mount!=null && !mount.records.has(Slot.DROP_CHECK)
                && source.checkDrops(source.manifest().transferBounds())!=null)
            mount.migration(source.manifest(),Slot.DROP_CHECK,mount.records.version(Slot.DROP_CHECK),new byte[0]);
        stage.publish(compressed);
    }

    // An empty request asks the receiver for its final exclusions. The source
    // validates that proposal on its own thread. Only the approved digest can
    // acquire a permit. Neither request nor proposal is a native write.
    private static final class AwaitingDrops extends IOException {}

    static byte[] token(byte[] proposal) {
        return digest(proposal).getBytes(StandardCharsets.US_ASCII);
    }

    private static void approveDepartures(Side source,LiveMount mount) throws IOException {
        var proposal=mount.records.value(Slot.DROP_CHECK);
        if (proposal.data()==null) throw new IOException("掉落物预检已取消");
        var bytes=transferFile(source).read();
        var mask=decodeMask(source,bytes,proposal.data());
        mask.requireAll(source.verifyRegion(bytes));
        var next=result(source,mask);
        var check=source.checkDrops(source.manifest().transferBounds());
        if (check!=null) check.validate(dropBounds(next),next.layoutRevision());
        mount.migration(source.manifest(),Slot.DROP_CHECK,proposal.version(),token(proposal.data()));
    }

    /** The native adapter validates the entire batch before requesting this permit.
     * After the permit, a failure must resume this exact install, never cancel it. */
    public static final class Installation {
        private final Side side;
        private final String source;
        private final boolean retry;
        private byte[] receipt;

        private Installation(Side side,byte[] batch) {
            this.side = side;
            source = identity(side,batch);
            retry = installFile(side).present();
        }

        /** Only permit already-identical native states on a retry. The incoming
         * selection, registry and result mask are rechecked before any write. */
        public boolean retry() { return retry; }

        public void begin(Exclusions exclusions,String registry) throws IOException {
            if (receipt != null || exclusions.manifest != side.manifest()) throw new IOException("重复或失效的原生安装请求");
            result(side,exclusions);
            byte[] body = (source + "\n" + digest(registry.getBytes(StandardCharsets.UTF_8)) + "\n" + exclusions.encode())
                .getBytes(StandardCharsets.US_ASCII);
            String token = digest(body);
            var mount=live(side);
            if (!retry && mount!=null && !mount.online()) throw new Pending("原生搬迁对端尚未连接");
            if (!retry && mount!=null && mount.records.has(Slot.DROP_CHECK)) {
                var proposal=mount.records.value(Slot.DROP_CHECK);
                if (proposal.data()==null) throw new IOException("掉落物预检已取消");
                if (proposal.data().length==0) {
                    mount.migration(side.manifest(),Slot.DROP_CHECK,proposal.version(),body);
                    throw new AwaitingDrops();
                }
                if (!java.util.Arrays.equals(proposal.data(),token.getBytes(StandardCharsets.US_ASCII)))
                    throw new Declined("核对掉落物后迁移范围或映射已变化，请重新划区");
            }
            side.manifest().ifCurrent(side.mainWorld(),() -> {
                if (destinationSaved(side) || !refusal(side).isEmpty()) throw new IOException("安装请求已失效");
                Batch intent = installFile(side);
                if (retry) requireToken(intent,token);
                else {
                    if (intent.present()) throw new IOException("安装请求已在进行中");
                    intent.publish(token.getBytes(StandardCharsets.US_ASCII));
                }
            });
            receipt = body;
        }
    }

    private static String identity(Side side,byte[] data) {
        var m = side.manifest();
        return m.zoneId() + " " + m.scopeEpoch() + " " + m.geometryRevision() + " "
            + m.layoutRevision() + " " + m.state() + " " + digest(data);
    }

    private static void requireToken(Batch path,String expected) throws IOException {
        if (!path.present() || !new String(path.read(),StandardCharsets.UTF_8).equals(expected))
            throw new IOException("原生安装事务、注册表或保留掩码已变化");
    }

    public static void receive(Side target) throws IOException {
        target.requireThread();
        refresh(target);
        if (target.special() == migration(target)) throw new IOException("只能在目标端安装迁移数据");
        byte[] bytes = transferFile(target).read();
        Batch receipt = receiptFile(target);
        if (receipt.present()) {
            readReceipt(target, bytes);
            return;
        }
        requireFreePorts(target,true);
        var installation = new Installation(target,bytes);
        target.installRegion(bytes,installation);
        if (installation.receipt == null) throw new IOException("原生目标未验证写入范围");
        if (live(target)==null) target.saveRegion();
        receipt.publish(installation.receipt);
    }

    private record Receipt(Exclusions mask,String token) {}

    private static Receipt readReceipt(Side side, byte[] data) throws IOException {
        var file = receiptFile(side);
        if (file.size() > 512 + 4 * ((ZoneCells.MAX_BINARY_BYTES + 2) / 3)) throw new IOException("迁移回执超限");
        byte[] bytes = file.read();
        String token = digest(bytes);
        requireToken(installFile(side),token);
        return new Receipt(decodeMask(side,data,bytes),token);
    }

    private static Exclusions decodeMask(Side side, byte[] data, byte[] bytes) throws IOException {
        String[] lines = new String(bytes,StandardCharsets.US_ASCII).split("\n", -1);
        if (lines.length != 3 || !lines[0].equals(identity(side,data)) || lines[1].length() != 64)
            throw new IOException("原生搬迁回执与封存数据不符");
        var exclusions = new Exclusions(side.manifest());
        exclusions.read(lines[2]);
        return exclusions;
    }

    public static void beginUnlock(Side main) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.ACTIVE)
            throw new IllegalStateException("只有主端可以开始归档方块盒");
        var bounds = main.manifest().bounds();
        if (bounds.terrain().empty() && main.manifest().needsCellMount()) throw new IOException("仍有独立方块在运行，须保留原生挂载");
        beginRegion(main,main.manifest().transition(bounds.terrain().empty() ? BlockBoxManifest.State.ARCHIVED : BlockBoxManifest.State.UNLOCKING));
    }

    public static void beginEdit(Side main, BlockBoxManifest next) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.ACTIVE || next.change() == null
            || !main.manifest().edit(next.change(), next.state() == BlockBoxManifest.State.CREATING).json().equals(next.json()))
            throw new IOException("时区范围已变化，请重新选择");
        beginRegion(main,next);
    }

    private static void beginRegion(Side main,BlockBoxManifest next) throws IOException {
        var mount=live(main);
        if (mount!=null) RegionEdit.replace(mount,main,next);
        else {
            if (!main.transfersIdle()) throw new IOException("时区仍有在途转运，须先结清");
            next.replace(main.mainWorld(),main.manifest());
        }
        main.refresh(next);
    }

    public static String refusal(Side side) throws IOException {
        String record=refusalRecord(side);
        return record.startsWith(LOCAL) ? record.substring(LOCAL.length()) : record;
    }

    private static String refusalRecord(Side side) throws IOException {
        if (side.manifest().state() != BlockBoxManifest.State.UNLOCKING
            && side.manifest().state() != BlockBoxManifest.State.CREATING) return "";
        var path = refusalFile(side);
        return path.present() ? new String(path.read(),StandardCharsets.UTF_8) : "";
    }

    /** Only the host cancelling the unstarted batch can certify a local rejection. */
    public static boolean resumeDeclined(Side main) throws IOException {
        main.requireThread();
        refresh(main);
        String record=refusalRecord(main);
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.UNLOCKING
                || record.isEmpty() || installing(main))
            throw new IOException("本次迁回没有可撤销的原生拒绝回执");
        boolean preview = record.startsWith(PREVIEW);
        var rejected = refusalFile(main);
        var staged = transferFile(main);
        cancel(main,BlockBoxManifest.State.ACTIVE);
        if (preview) MappingControl.consumed(main.mainWorld());
        staged.discard();
        rejected.discard();
        return record.startsWith(LOCAL);
    }

    public static void cancelCreating(Side main) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.CREATING)
            throw new IOException("当前方块盒已开始接管");
        if (installing(main)) throw new IOException("客端已开始安装，请完成接管后再迁回");
        boolean preview = refusal(main).startsWith(PREVIEW);
        var staged = transferFile(main);
        var declined = refusalFile(main);
        cancel(main,BlockBoxManifest.State.ARCHIVED);
        if (preview) MappingControl.consumed(main.mainWorld());
        staged.discard();
        declined.discard();
    }

    private static void cancel(Side main,BlockBoxManifest.State state) throws IOException {
        var current = main.manifest();
        var next = current.transition(state);
        next.replace(main.mainWorld(),current,() -> {
            if (installing(main)) throw new IOException("目标已经开始写入，无法撤销迁移");
        });
        main.refresh(next);
    }

    static boolean changing(Side side) {
        var phase=side.manifest().state();
        return phase==BlockBoxManifest.State.CREATING || phase==BlockBoxManifest.State.UNLOCKING;
    }

    /** The paused peer and the closing server may finish an existing permit.
     * Only the host can withdraw an unstarted batch, under the same layout CAS. */
    static boolean finishGranted(Side side,boolean stopping) throws IOException {
        if (!changing(side) || live(side)==null) return false;
        refresh(side);
        if (!changing(side)) return false;
        boolean returning=migration(side);
        if (!installing(side)) {
            if (!stopping) return false;
            try {
                if (side.special()) {
                    // The host may be about to issue the first return permit.
                    // Its mount serializes this refusal with that exact write.
                    if (returning && refusal(side).isEmpty())
                        refusalFile(side).publish("原生客端正在退出，迁回尚未获准".getBytes(StandardCharsets.UTF_8));
                } else cancel(side,returning ? BlockBoxManifest.State.ACTIVE : BlockBoxManifest.State.ARCHIVED);
                return false;
            } catch (IOException changed) {
                if (!installing(side)) throw changed;
            }
        }
        if (!destinationSaved(side) && side.special()!=returning) receive(side);
        if (destinationSaved(side)) {
            if (!side.special()) finish(side);
            else if (returning) clearReturned(side);
        }
        return changing(side);
    }

    static void clearReturned(Side peer) throws IOException {
        peer.requireThread();
        if (clearedFile(peer).present()) return;
        requireFreePorts(peer,false);
        var bytes = transferFile(peer).read();
        var receipt = readReceipt(peer,bytes);
        var excluded = receipt.mask();
        excluded.requireAll(peer.verifyRegion(bytes));
        var before = peer.manifest();
        var after = result(peer,excluded);
        peer.departDrops(before.transferBounds(), dropBounds(after), after.layoutRevision());
        peer.retireRegion(excluded,after);
        if (live(peer)==null) peer.saveRegion();
        clearedFile(peer).publish(receipt.token().getBytes(StandardCharsets.US_ASCII));
    }

    private static ZoneBounds dropBounds(BlockBoxManifest next) {
        var b = next.bounds();
        return next.state() == BlockBoxManifest.State.ARCHIVED ? ZoneBounds.emptyBox(b.minX, b.minY, b.minZ) : b;
    }

    public static void finish(Side main) throws IOException {
        main.requireThread();
        refresh(main);
        if (main.special()) throw new IllegalStateException("只有主端可以提交方块盒搬迁");
        boolean returning = migration(main);
        // Even a full unlock must drain the guest's ground stacks before the peer world is parked.
        Batch cleared = returning ? clearedFile(main) : null;
        if (cleared != null && !cleared.present()) return;
        byte[] bytes = transferFile(main).read();
        var saved = readReceipt(main,bytes);
        if (cleared != null) requireToken(cleared,saved.token());
        var excluded = saved.mask();
        var old = main.manifest();
        var next = result(main,excluded);
        if (returning) main.receiveDrops(dropBounds(next), next.layoutRevision());
        else {
            requireFreePorts(main,false);
            main.departDrops(old.transferBounds(), next.bounds(), next.layoutRevision());
            main.seedRegion(bytes, excluded);
            if (live(main)==null) main.saveRegion();
        }
        Batch stage = transferFile(main), receipt = receiptFile(main), intent = installFile(main);
        next.replace(main.mainWorld(), old);
        main.refresh(next);
        TerrainMapping.complete(main,old);
        stage.discard();
        receipt.discard();
        intent.discard();
        if (cleared != null) cleared.discard();
    }

    public static void refresh(Side side) throws IOException {
        side.refresh(side.manifest().reload(side.mainWorld()));
    }

    static boolean waitingForSource(Side side) {
        return !transferFile(side).present();
    }

    static boolean installing(Side side) {
        return installFile(side).present() || destinationSaved(side);
    }

    public static boolean destinationSaved(Side side) {
        return receiptFile(side).present();
    }

    public static void phase(Side main, BlockBoxManifest.State state) throws IOException {
        main.requireThread();
        var old = main.manifest();
        var manifest = old.transition(state);
        manifest.replace(main.mainWorld(), old);
        main.refresh(manifest);
    }

    public static boolean migration(Side session) {
        return switch (session.manifest().state()) {
            case CREATING -> false;
            case UNLOCKING -> true;
            default -> throw new IllegalStateException("方块盒当前不在原生搬迁阶段");
        };
    }

    private static LiveMount live(Side side) {
        return LiveMount.find(side.mainWorld(),side.manifest().zoneId());
    }

    /** Live install permits compete with cancellation at the host's layout CAS. Detached
     * readers can still inspect a sealed administrative transfer without a running world. */
    private record Batch(Side side,BlockBoxManifest basis,LiveMount mount,Slot slot,Path path) {
        boolean present() { return mount==null ? Files.isRegularFile(path) : mount.records.has(slot); }
        long size() throws IOException {
            return mount==null ? Files.size(path) : read().length;
        }
        byte[] read() throws IOException {
            if (mount!=null) {
                mount.require(basis);
                var data=mount.records.value(slot).data();
                if (data==null) throw new IOException("尚未发布原生搬迁记录 "+slot);
                return data;
            }
            if (Files.size(path)>slot.limit) throw new IOException("原生搬迁记录超出暂存预算");
            return Files.readAllBytes(path);
        }
        void publish(byte[] data) throws IOException {
            if (mount==null) AtomicFiles.atomicBytes(path,data);
            else {
                if (mount.records.has(slot)) throw new IOException("搬迁步骤已经提交 "+slot);
                mount.migration(basis,slot,mount.records.version(slot),data);
            }
        }
        void discard() throws IOException {
            // Live slots retire atomically with the layout decision.
            if (mount==null) Files.deleteIfExists(path);
        }
    }

    private static Batch batch(Side session,Slot slot,String suffix) {
        var manifest=session.manifest();
        var name=migration(session) ? "restore-box" : "create-box";
        if (manifest.change()!=null) name+="-"+manifest.geometryRevision();
        return new Batch(session,manifest,live(session),slot,manifest.directory(session.mainWorld()).resolve(name+suffix));
    }

    private static Batch refusalFile(Side session) { return batch(session,Slot.REFUSAL,".declined"); }
    private static Batch transferFile(Side session) { return batch(session,Slot.TERRAIN,".nbt"); }
    private static Batch installFile(Side session) { return batch(session,Slot.PERMIT,".installing"); }
    private static Batch receiptFile(Side session) { return batch(session,Slot.RECEIPT,".ready"); }
    private static Batch clearedFile(Side session) { return batch(session,Slot.CLEARED,".cleared"); }

    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }
}
