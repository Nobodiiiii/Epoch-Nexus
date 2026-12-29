package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.DropLayout;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** One shared peer save. During a partial migration bounds fences the union of the old and new parts. */
public record BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                               String targetVersion, State state, long geometryRevision, long scopeEpoch, ZoneBounds change,
                               long layoutRevision, ZoneCells aligned, ZoneCells alignedRetained,
                               Map<Long,UUID> spaces) implements ResourceScope {
    public BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                            String targetVersion, State state, long geometryRevision, long scopeEpoch, ZoneBounds change,
                            long layoutRevision, ZoneCells aligned, ZoneCells alignedRetained) {
        this(zoneId,bounds,mainInstanceId,targetInstanceId,targetVersion,state,geometryRevision,scopeEpoch,
            change,layoutRevision,aligned,alignedRetained,Map.of());
    }
    public BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                            String targetVersion, State state, long geometryRevision, long scopeEpoch, ZoneBounds change, long layoutRevision) {
        this(zoneId, bounds, mainInstanceId, targetInstanceId, targetVersion, state, geometryRevision, scopeEpoch,
            change, layoutRevision, ZoneCells.EMPTY, ZoneCells.EMPTY);
    }

    public BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                            String targetVersion, State state, long geometryRevision, long scopeEpoch, ZoneBounds change) {
        this(zoneId, bounds, mainInstanceId, targetInstanceId, targetVersion, state, geometryRevision, scopeEpoch, change, geometryRevision);
    }

    public BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                            String targetVersion, State state, long geometryRevision, long scopeEpoch) {
        this(zoneId, bounds, mainInstanceId, targetInstanceId, targetVersion, state, geometryRevision, scopeEpoch, null);
    }
    public enum State { CREATING, ACTIVE, DEGRADED, UNLOCKING, ARCHIVED }
    private static final int SCHEMA = 5;
    private static int generatedSchema(String version) {
        var height=GameVersion.height(version);
        return height.minY()==0 && height.maxY()==256 ? 7 : 6;
    }
    private static final Pattern INSTANCE = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    public BlockBoxManifest {
        Objects.requireNonNull(zoneId);
        Objects.requireNonNull(state);
        spaces=Map.copyOf(spaces);
        for (long pos:spaces.keySet()) if (!bounds.cells().contains(pos) && !aligned.contains(pos))
            throw new IllegalArgumentException("移动空间格缺少单格归属");
        if (bounds == null || !bounds.isBlockBox() || geometryRevision < 0 || layoutRevision < geometryRevision || scopeEpoch < 1)
            throw new IllegalArgumentException("无效方块盒几何或写权代次");
        if (state == State.ARCHIVED && (!bounds.terrain().empty() || !bounds.cells().isEmpty() || !aligned.isEmpty()))
            throw new IllegalArgumentException("归档时区仍有写权");
        if (bounds.cells().overlaps(aligned) || !alignedRetained.subsetOf(aligned)
                || !alignedRetained.isEmpty() && (change == null || state != State.CREATING || !alignedRetained.coveredBy(change)))
            throw new IllegalArgumentException("单格来源与归属冲突");
        if (change != null) {
            if (bounds.terrain().empty() || state != State.CREATING && state != State.UNLOCKING)
                throw new IllegalArgumentException("无效的局部迁移阶段");
            change = member(bounds, change);
        }
        requireInstance(mainInstanceId);
        requireInstance(targetInstanceId);
        if (mainInstanceId.equals(targetInstanceId) || !GameVersion.supports(targetVersion, GameVersion.Feature.NATIVE_BOX))
            throw new IllegalArgumentException("方块盒需要独立的受支持目标实例");
        var height = GameVersion.height(targetVersion);
        var generated=bounds.generated();
        if (!generated.isEmpty() && (generated.minY()!=height.minY() || generated.maxY()!=height.maxY()))
            throw new IllegalArgumentException("生成列高度与所属版本不符");
        if (bounds.minY < height.minY() || bounds.maxY > height.maxY())
            throw new IllegalArgumentException("时区超出目标版本 " + targetVersion + " 的原生高度");
        for (var part : bounds.terrain().parts()) if (part.isChunkPart()
                && (part.minY != height.minY() || part.maxY != height.maxY() || part.partId() == null))
            throw new IllegalArgumentException("整列时区需要独立标识和所属版本的完整建造高度");
    }

    public ZoneBounds transferBounds() { return change == null ? bounds.terrain() : change; }

    /** The scheduler must visit a mixed column on both sides. A visit grants no
     * write permission. Block entities, changes and proxies still check each cell. */
    public boolean ticksWholeColumn(boolean guest,int x,int z) {
        if (!bounds.wholeColumnAt(x,z)) throw new IllegalArgumentException("Expected a leased column");
        if (state == State.ARCHIVED || guest && state == State.DEGRADED) return false;
        if ((state == State.CREATING || state == State.UNLOCKING) && transferBounds().wholeColumnAt(x,z)) return false;
        return guest || !bounds.solidColumnAt(x,z);
    }

    /** During a cold mount the guest has no simulation authority yet. On the
     * main side only the face neighbours lack their native recipients. */
    public boolean holdScheduled(boolean guest,boolean live,boolean saving,int x,int y,int z) {
        if (guest && !live) return true;
        if (state!=State.ACTIVE && state!=State.DEGRADED) return false;
        return (!live || saving) && bounds.isBoundaryBlock(x,y,z);
    }

    /** Fencing includes clipped source layers until the height-discard receipt. */
    public boolean frozen(int x,int y,int z) {
        if (state != State.CREATING && state != State.UNLOCKING) return false;
        var area = transferBounds();
        if (area.ownsBlock(x,y,z)) return true;
        return state == State.CREATING && (area.requestedFloor() < area.minY || area.requestedCeiling() > area.maxY)
            && area.owns(x+.5,z+.5)
            && y >= area.requestedFloor() && y < area.requestedCeiling();
    }

    /** The adapter supplies ownership including private storage and any short-lived reservation.
     * Internal writes and captured placements are scoped to one address by the adapter. */
    public boolean permitsWrite(boolean special, boolean owned, boolean reserved, int x, int y, int z) {
        return writeDenial(special,owned,reserved,x,y,z)==null;
    }

    public String writeDenial(boolean special, boolean owned, boolean reserved, int x, int y, int z) {
        if (reserved) return "RESERVED";
        if (state == State.ARCHIVED) return special ? "ARCHIVED" : null;
        if (!owned) return "NOT_OWNER";
        if (frozen(x,y,z)) return "FROZEN";
        // A regional edit suspends only its transfer volume. A disconnected guest cannot write.
        return state == State.ACTIVE || change != null || !special ? null : "OFFLINE";
    }

    /** A claim can agree with the surrounding lease. Keep its placement intent
     * on disk without a redundant projection or player boundary. */
    public boolean claimed(long p) { return bounds.cells().contains(p) || aligned.contains(p); }

    /** New columns never replace a placement or run the migration of an existing region.
     * Two revision steps leave the ordered single-cell marker parity unchanged. */
    BlockBoxManifest generate(java.util.Collection<ChunkKey> keys) {
        if (state!=State.ACTIVE || change!=null || keys.isEmpty())
            throw new IllegalArgumentException("不能在迁移中分配生成列");
        var columns=bounds.generated().add(keys);
        if (columns.size()!=bounds.generated().size()+keys.size())
            throw new IllegalArgumentException("原生生成列重复");
        var height=GameVersion.height(targetVersion);
        var shape=bounds.withGenerated(columns,height.minY(),height.maxY());
        return new BlockBoxManifest(zoneId,shape,mainInstanceId,targetInstanceId,targetVersion,
            state,geometryRevision,scopeEpoch,null,Math.addExact(layoutRevision,2L*keys.size()),aligned,alignedRetained,spaces);
    }

    /** A moving-space binding still needs its native mount when the cell agrees
     * with the surrounding ownership and therefore has no projected bit. */
    public boolean needsCellMount() { return !bounds.cells().isEmpty() || !spaces.isEmpty(); }

    /** Storage identity only. A column binding never grants access to its cells. */
    public UUID boundSpace(long key) {
        var id=spaces.get(key);
        return id!=null ? id : bounds.storageSpace(ZoneCells.x(key)>>4,ZoneCells.z(key)>>4);
    }

    /** An unassigned grid cell belongs to the space provider. The save coordinator
     * can be on either side. Explicit areas and individual grants still win. */
    public boolean ownsCell(long pos, boolean guest, boolean spatialHost, UUID space) {
        boolean assigned = bounds.ownsBlock(ZoneCells.x(pos), ZoneCells.y(pos), ZoneCells.z(pos));
        if (space != null && !assigned && !claimed(pos)
                && bounds.storageSpace(ZoneCells.x(pos)>>4,ZoneCells.z(pos)>>4)==null) return spatialHost;
        return assigned == guest;
    }

    /** A private moving grid can have a different native writer from the terrain at the
     * same numeric coordinates. Keep its UUID on the ordinary cell claim until retirement. */
    public BlockBoxManifest placeInSpace(long pos, UUID space, boolean guest) {
        return placeInSpace(java.util.Collections.singletonMap(pos,space),guest);
    }

    public BlockBoxManifest placeInSpace(Map<Long,UUID> targets,boolean guest) {
        if (state!=State.ACTIVE || change!=null) throw new IllegalStateException("时区尚未就绪");
        var flips=new ZoneCells.Builder();
        var pins=new ZoneCells.Builder();
        var bindings=new HashMap<>(spaces);
        for (var entry:targets.entrySet()) {
            long pos=entry.getKey();
            var space=entry.getValue();
            boolean owns=bounds.ownsBlock(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos))==guest;
            if (claimed(pos)) {
                if (!owns || !Objects.equals(spaces.get(pos),space)) throw new IllegalArgumentException("目标格归属冲突");
                continue;
            }
            if (space!=null) bindings.put(pos,space);
            if (!owns) flips.set(pos,true);
            else if (space!=null) pins.set(pos,true);
        }
        var added=flips.build();
        var silent=pins.build();
        if (added.isEmpty() && silent.isEmpty()) return this;
        return new BlockBoxManifest(zoneId,added.isEmpty() ? bounds : bounds.withCells(bounds.cells().union(added)),
            mainInstanceId,targetInstanceId,targetVersion,state,geometryRevision,scopeEpoch,null,
            Math.addExact(layoutRevision,added.size()+2L*silent.size()),aligned.union(silent),ZoneCells.EMPTY,bindings);
    }

    public BlockBoxManifest single(long position, boolean present) {
        if (state != State.ACTIVE || change != null) throw new IllegalStateException("时区尚未就绪");
        if (claimed(position) == present) return this;
        var one = ZoneCells.EMPTY.with(position,true);
        return present ? placed(one) : released(one);
    }

    public BlockBoxManifest released(ZoneCells removed) {
        if (state != State.ACTIVE || change != null) throw new IllegalArgumentException("时区尚未就绪");
        if (removed.isEmpty()) return this;
        var next = bounds.cells().subtract(removed);
        var pins = aligned.subtract(removed);
        int silent = aligned.size() - pins.size();
        if (bounds.cells().size() - next.size() + silent != removed.size())
            throw new IllegalArgumentException("单格归属已变化");
        // A dormant pin changes the durable layout but flips no projected bit.
        // Count it as an acquire/release pair to preserve the delta parity invariant.
        var bindings=spaces;
        if (!bindings.isEmpty()) {
            bindings=new HashMap<>(spaces);
            bindings.keySet().removeIf(removed::contains);
        }
        return new BlockBoxManifest(zoneId, bounds.withCells(next), mainInstanceId, targetInstanceId, targetVersion,
            state, geometryRevision, scopeEpoch, null, Math.addExact(layoutRevision, removed.size() + silent), pins, ZoneCells.EMPTY,bindings);
    }

    /** One manifest CAS. Layout patches count changed positions, even for a single use. */
    public BlockBoxManifest placed(ZoneCells additions) {
        if (state != State.ACTIVE || change != null) throw new IllegalStateException("时区尚未就绪");
        if (additions.isEmpty()) return this;
        var cells = bounds.cells().union(additions);
        if (cells.size() != bounds.cells().size() + additions.size() || aligned.overlaps(additions))
            throw new IllegalArgumentException("放置坐标已被占用");
        return new BlockBoxManifest(zoneId, bounds.withCells(cells), mainInstanceId, targetInstanceId, targetVersion,
            state, geometryRevision, scopeEpoch, null, Math.addExact(layoutRevision, additions.size()), aligned, ZoneCells.EMPTY,spaces);
    }

    public static ZoneBounds member(ZoneBounds bounds, ZoneBounds part) {
        var key = part.writeGeometry();
        if (part.isChunkPart()) {
            var generated = bounds.generatedPart(part.minChunkX,part.minChunkZ);
            if (generated!=null && generated.writeGeometry().equals(key)) return generated;
        }
        for (var candidate : bounds.terrain().parts()) if (candidate.writeGeometry().equals(key)) return candidate;
        throw new IllegalArgumentException("指定时区已经变化，请重新选择");
    }

    public BlockBoxManifest edit(ZoneBounds part, boolean adding) {
        if (state != State.ACTIVE || !part.cells().isEmpty() || part.parts().size() != 1)
            throw new IllegalArgumentException("请等待当前时区变更完成");
        var parts = new ArrayList<>(bounds.terrain().parts());
        if (adding) parts.add(part);
        else member(bounds, part);
        var next = bounds;
        var pins = aligned;
        var origins = ZoneCells.EMPTY;
        if (adding) {
            // A pre-existing guest block now agrees with the surrounding region.
            // A pinned host block becomes a hole. Neither position may be installed.
            var guest = bounds.cells().inside(part);
            var host = aligned.inside(part);
            if (part.takesMaterials() && !host.isEmpty())
                throw new IllegalArgumentException(BlockOperation.reasonAt(host.positions()[0], "已由主端独立占用"));
            origins = bounds.retained().intersect(guest);
            pins = aligned.subtract(host).union(guest);
            next = ZoneBounds.union(parts).withGenerated(bounds.generated()).withCells(bounds.cells().subtract(guest).union(host),
                bounds.retained().subtract(guest));
        }
        long revision = Math.incrementExact(layoutRevision);
        return new BlockBoxManifest(zoneId, next, mainInstanceId, targetInstanceId, targetVersion,
            adding ? State.CREATING : State.UNLOCKING, revision, scopeEpoch, part, revision, pins, origins,spaces);
    }

    public BlockBoxManifest transition(State next) {
        if (next == State.ARCHIVED && (state == State.UNLOCKING || state == State.CREATING))
            return removeRegion(ZoneCells.EMPTY, ZoneCells.EMPTY);
        if (next == State.ARCHIVED && (needsCellMount() || !bounds.generated().isEmpty()))
            throw new IllegalStateException("仍有独立归属或原生生成列");
        if (change != null && next != State.ACTIVE) throw new IllegalArgumentException("无效的局部迁移结果");
        long revision = geometryRevision, layout = layoutRevision;
        var result = bounds;
        var pins = aligned;
        if (change != null) {
            revision = layout = Math.incrementExact(layout);
            // Automatically retained states that are home again no longer need
            // a reservation. Manual placements keep theirs across future edits.
            pins = pins.subtract(alignedRetained);
        }
        if (next == State.ARCHIVED) {
            result = ZoneBounds.emptyBox(0,0,0);
            pins = ZoneCells.EMPTY;
            revision = layout = Math.incrementExact(layout);
        }
        return new BlockBoxManifest(zoneId, result, mainInstanceId, targetInstanceId, targetVersion, next, revision,
            scopeEpoch, null, layout, pins, ZoneCells.EMPTY,spaces);
    }

    /** Commit a destination's exact exclusions together with the ownership transition. */
    public BlockBoxManifest activate(ZoneCells home) {
        if (state != State.CREATING) throw new IllegalStateException("当前不是划区阶段");
        if (transferBounds().takesMaterials() && (!home.isEmpty() || !bounds.cells().inside(transferBounds()).isEmpty()))
            throw new IllegalArgumentException("材料工作范围不能包含主端保留格");
        var next = transition(State.ACTIVE);
        if (home.isEmpty()) return next;
        if (!home.coveredBy(transferBounds()) || home.overlaps(bounds.cells()) || home.overlaps(aligned))
            throw new IllegalArgumentException("保留方块越界或覆盖已有归属");
        var shape = next.bounds.withCells(bounds.cells().union(home), bounds.retained().union(home));
        return new BlockBoxManifest(zoneId, shape, mainInstanceId, targetInstanceId, targetVersion,
            next.state, next.geometryRevision, scopeEpoch, null, Math.incrementExact(next.layoutRevision),
            next.aligned, ZoneCells.EMPTY,spaces);
    }

    /** On return the destination is the host. Unrepresentable guest blocks
     * remain with the same native writer even after releasing the last region. */
    public BlockBoxManifest returned(ZoneCells guest, ZoneCells discarded) {
        if (state != State.UNLOCKING) throw new IllegalStateException("当前不是迁回阶段");
        return removeRegion(guest, discarded);
    }

    private BlockBoxManifest removeRegion(ZoneCells guest, ZoneCells discarded) {
        var area = transferBounds();
        if (!guest.coveredBy(area) || !discarded.coveredBy(area) || guest.overlaps(discarded)
                || guest.overlaps(bounds.cells()) || guest.overlaps(aligned))
            throw new IllegalArgumentException("迁回结果越界或覆盖已有归属");
        var remaining = new ArrayList<>(bounds.terrain().parts());
        if (change == null) remaining.clear();
        else remaining.remove(change);
        var generated=bounds.generated();
        if (change!=null && change.isChunkPart() && generated.contains(change.minChunkX,change.minChunkZ))
            generated=generated.remove(change.minChunkX,change.minChunkZ);
        if (change==null && !generated.isEmpty()) throw new IllegalStateException("不能批量丢弃原生生成列");
        var terrain = (remaining.isEmpty() ? ZoneBounds.emptyBox(area.minX, area.minY, area.minZ) : ZoneBounds.union(remaining))
            .withGenerated(generated);
        var host = bounds.cells().inside(area);
        var existing = aligned.inside(area);
        var pins = aligned.subtract(existing).union(host.subtract(bounds.retained())).subtract(discarded);
        var cells = bounds.cells().subtract(host).union(existing).union(guest).subtract(discarded);
        var automatic = bounds.retained().subtract(host).union(alignedRetained).union(guest).subtract(discarded);
        boolean archive = change == null && cells.isEmpty() && spaces.isEmpty();
        long revision = Math.incrementExact(layoutRevision);
        var shape = archive ? ZoneBounds.emptyBox(0,0,0) : terrain.withCells(cells,automatic);
        return new BlockBoxManifest(zoneId, shape, mainInstanceId, targetInstanceId, targetVersion,
            archive ? State.ARCHIVED : State.ACTIVE, revision, scopeEpoch, null, revision,
            archive ? ZoneCells.EMPTY : pins, ZoneCells.EMPTY,spaces);
    }

    static void requirePosition(int x, int y, int z) {
        int limit = ChunkKey.LIMIT * 16;
        if (x < -limit || x >= limit || z < -limit || z >= limit || y < ZoneBounds.MIN_BOX_Y || y >= ZoneBounds.MAX_BOX_Y)
            throw new IllegalArgumentException("方块盒更新位置超出世界范围");
    }

    static void requireInstance(String value) {
        if (value == null || !INSTANCE.matcher(value).matches()) throw new IllegalArgumentException("无效实例标识");
    }

    private static Path directory(Path mainWorld, UUID zoneId) {
        return mainWorld.resolve("nexus").resolve("box-zones").resolve(zoneId.toString());
    }

    public Path directory(Path mainWorld) { return directory(mainWorld, zoneId); }
    public Path peerWorld(Path mainWorld) { return WorldOwners.peerWorld(mainWorld,targetVersion); }
    public Path ledgerPath(Path mainWorld) { return directory(mainWorld).resolve("transfer-pending.json"); }
    public Path manifestPath(Path mainWorld) { return directory(mainWorld).resolve("manifest.json"); }

    public void save(Path mainWorld) throws IOException {
        var live=LiveMount.find(mainWorld,zoneId);
        if (live!=null) {
            replace(mainWorld,live.read(null));
            return;
        }
        write(mainWorld,null);
    }

    void write(Path mainWorld, BlockBoxManifest expected) throws IOException {
        Path manifest = manifestPath(mainWorld);
        Path peer = peerWorld(mainWorld);
        if (!AtomicFiles.inside(manifest, mainWorld) || !AtomicFiles.inside(peer, mainWorld))
            throw new IOException("方块盒存档路径在主世界目录之外");
        Files.createDirectories(peer);
        Files.createDirectories(manifest.getParent());
        OwnershipJournal.save(manifest,this,expected);
    }

    DropLayout dropLayout() { return new DropLayout(zoneId, scopeEpoch, layoutRevision, bounds); }

    /** Both native servers can add or retire a cell. Serialize with regional edits and recheck the complete lease. */
    public void replace(Path mainWorld, BlockBoxManifest expected) throws IOException {
        replace(mainWorld,expected,() -> {});
    }

    @FunctionalInterface interface Checked { void run() throws IOException; }

    void replace(Path mainWorld, BlockBoxManifest expected,Checked guard) throws IOException {
        if (!zoneId.equals(expected.zoneId) || scopeEpoch != expected.scopeEpoch
            || !mainInstanceId.equals(expected.mainInstanceId) || !targetInstanceId.equals(expected.targetInstanceId)
            || !targetVersion.equals(expected.targetVersion) || layoutRevision < expected.layoutRevision)
            throw new IOException("时区的挂载凭据已失效");
        var live=LiveMount.find(mainWorld,zoneId);
        if (live!=null) {
            live.replace(expected,this,guard);
            return;
        }
        expected.ifCurrent(mainWorld,() -> {
            guard.run();
            NativeSaveBarrier.beforeReplace(mainWorld,expected,this);
            if (expected.state == State.ACTIVE && layoutRevision != expected.layoutRevision)
                expected.dropLayout().checkStored(directory(mainWorld), bounds);
            write(mainWorld,expected);
        });
    }

    /** Only publish the debit under the manifest lock. Entity removal and the
     * native save can call back into the checkpoint barrier and must run outside it. */
    public void publishDropDebit(Path mainWorld, boolean guest, byte[] job) throws IOException {
        var mount=LiveMount.find(mainWorld,zoneId);
        if (mount!=null) {
            mount.changeDrops(guest,this,null,job);
            return;
        }
        var path = directory(mainWorld).resolve(guest ? "guest-drops.json" : "main-drops.json");
        ifCurrent(mainWorld, () -> {
            if (!Files.notExists(path)) throw new IOException("上一批掉落物尚未接收");
            AtomicFiles.atomicBytes(path,job);
        });
    }

    /** Serialize the first native write permit with cancellation and manifest CAS. */
    void ifCurrent(Path mainWorld, Checked action) throws IOException {
        var live=LiveMount.find(mainWorld,zoneId);
        if (live!=null) {
            live.require(this);
            action.run();
            return;
        }
        Path lock = directory(mainWorld).resolve("manifest.lock");
        if (!AtomicFiles.inside(lock, mainWorld)) throw new IOException("时区清单锁路径无效");
        synchronized (BlockBoxManifest.class) {
            try (var channel = java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.CREATE,
                     java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                 var ignored = channel.lock()) {
                if (reload(mainWorld) != this)
                    throw new IOException("时区归属已经变化，请重新操作");
                action.run();
            }
        }
    }

    public static BlockBoxManifest load(Path mainWorld, UUID zoneId) throws IOException {
        return load(mainWorld, zoneId, null);
    }

    /** Polling an unchanged zone must not rebuild its spans, section masks or render tree. */
    public BlockBoxManifest reload(Path mainWorld) throws IOException {
        return load(mainWorld, zoneId, this);
    }

    private static BlockBoxManifest load(Path mainWorld, UUID zoneId, BlockBoxManifest previous) throws IOException {
        var live=LiveMount.find(mainWorld,zoneId);
        if (live!=null) return live.read(previous);
        Path manifest = directory(mainWorld, zoneId).resolve("manifest.json");
        if (!AtomicFiles.inside(manifest, mainWorld)) throw new IOException("方块盒清单路径在主世界目录之外");
        try {
            return OwnershipJournal.read(manifest,zoneId,previous);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("无效方块盒清单 " + manifest, invalid);
        }
    }

    public JsonObject json() {
        var data = root(bounds);
        if (!aligned.isEmpty()) data.addProperty("aligned",aligned.encode());
        if (!alignedRetained.isEmpty()) data.addProperty("alignedRetained",alignedRetained.encode());
        return data;
    }

    JsonObject root(ZoneBounds shape) {
        var data = AtomicFiles.objectOf("schema", shape.generated().isEmpty() ? SCHEMA : generatedSchema(targetVersion),
            "zoneId", zoneId, "geometry", shape.writeGeometry(),
            "mainInstanceId", mainInstanceId, "targetInstanceId", targetInstanceId, "targetVersion", targetVersion,
            "state", state, "geometryRevision", geometryRevision, "scopeEpoch", scopeEpoch);
        if (layoutRevision != geometryRevision) data.addProperty("layoutRevision", layoutRevision);
        if (change != null) data.add("change", change.writeGeometry());
        if (!spaces.isEmpty()) {
            var ids=new JsonObject();
            spaces.forEach((at,id)->ids.addProperty(Long.toString(at),id.toString()));
            data.add("spaceCells",ids);
        }
        return data;
    }

    public static BlockBoxManifest read(JsonObject data) {
        requireSchema(data);
        if (data.has("ownership") || !data.has("geometry") || !data.get("geometry").isJsonObject())
            throw new IllegalArgumentException("需要完整的方块盒几何与归属");
        return parse(data,ZoneBounds.readGeometry(data.getAsJsonObject("geometry")),
            data.has("aligned") ? ZoneCells.decode(BoxJson.string(data.get("aligned"))) : ZoneCells.EMPTY,
            data.has("alignedRetained") ? ZoneCells.decode(BoxJson.string(data.get("alignedRetained"))) : ZoneCells.EMPTY);
    }

    static void requireSchema(JsonObject data) {
        int schema = BoxJson.integer(data.get("schema"));
        var geometry=data.get("geometry");
        boolean generated=geometry!=null && geometry.isJsonObject() && geometry.getAsJsonObject().has("generated");
        int expected=generated ? generatedSchema(BoxJson.string(data.get("targetVersion"))) : SCHEMA;
        if (schema!=expected)
            throw new IllegalArgumentException("时区清单格式 " + schema + " 不兼容，当前需要 " + expected + "。请用原构建打开存档。");
    }

    static BlockBoxManifest parse(JsonObject data, ZoneBounds bounds, ZoneCells pins, ZoneCells origins) {
        requireSchema(data);
        if ((BoxJson.integer(data.get("schema"))==SCHEMA) != bounds.generated().isEmpty())
            throw new IllegalArgumentException("时区清单版本与生成列不符");
        var state = State.valueOf(BoxJson.string(data.get("state")));
        var spaces=new HashMap<Long,UUID>();
        if (data.has("spaceCells")) data.getAsJsonObject("spaceCells").entrySet().forEach(e->
            spaces.put(Long.parseLong(e.getKey()),BoxJson.uuid(e.getValue())));
        return new BlockBoxManifest(BoxJson.uuid(data.get("zoneId")), bounds,
            BoxJson.string(data.get("mainInstanceId")), BoxJson.string(data.get("targetInstanceId")),
            BoxJson.string(data.get("targetVersion")), state,
            BoxJson.number(data.get("geometryRevision")), BoxJson.number(data.get("scopeEpoch")),
            data.has("change") ? ZoneBounds.readGeometry(data.getAsJsonObject("change")) : null,
            BoxJson.number(data.get(data.has("layoutRevision") ? "layoutRevision" : "geometryRevision")), pins, origins,spaces);
    }
}
