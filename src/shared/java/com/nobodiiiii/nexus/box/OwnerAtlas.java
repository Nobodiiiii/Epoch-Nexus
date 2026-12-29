package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.SectionOwners;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Immutable ownership for a single world dimension. A binary layout reuses its
 * existing spatial index. Three or four participants compile absolute owners
 * with precedence placement/retention > work area > player region > host.
 */
public final class OwnerAtlas {
    public static final int UNAVAILABLE = -1;
    public enum Use { PLAYER, BLOCK, MENU, RESOURCE, DROP }
    public record Lease(int slot,UUID zone,long epoch,long layout,boolean online) {}
    public record Revision(UUID world,String dimension,long directory,List<Lease> leases) {
        public Revision { leases = List.copyOf(leases); }
    }
    private record Page(SectionOwners players,SectionOwners blocks) {}
    private final WorldOwners owners;
    private final Revision revision;
    private final BlockBoxManifest[] manifests;
    private final ZoneBounds[] spaces,work;
    private final Map<Section,Page> pages;
    private final int peer, members, available;
    private final GameVersion.Height[] heights;

    /** Load complete, published leases. A missing or mid-transaction participant
     * must never be interpreted as unclaimed space. */
    public static OwnerAtlas load(Path main) throws IOException {
        var table = WorldOwners.load(main);
        var zones = new ArrayList<BlockBoxManifest>();
        for (var owner : table.slots()) if (owner.slot() != 0)
            zones.add(BlockBoxManifest.load(main,owner.lease()));
        if (!table.equals(WorldOwners.load(main))) throw new IOException("读取期间原生参与方已变化");
        for (var m : zones) if (m.reload(main) != m) throw new IOException("读取期间区段归属已变化");
        return new OwnerAtlas(table,"minecraft:overworld",zones);
    }

    public OwnerAtlas(WorldOwners owners,String dimension,Collection<BlockBoxManifest> leases) throws IOException {
        this(owners,dimension,leases,null,null);
    }

    private OwnerAtlas(WorldOwners owners,String dimension,Collection<BlockBoxManifest> leases,
                       OwnerAtlas before,Set<Section> changes) throws IOException {
        if (dimension == null || dimension.isEmpty() || leases.size() != owners.slots().size()-1)
            throw new IOException("缺少维度或原生所有者");
        this.owners = owners;
        int n = owners.slots().size();
        manifests = new BlockBoxManifest[n];
        spaces = new ZoneBounds[n];
        work = new ZoneBounds[n];
        heights = new GameVersion.Height[n];
        for (var entry : owners.slots()) heights[entry.slot()] = GameVersion.height(entry.version());
        int assigned = 1, live = 1;
        for (var m : leases) {
            int slot = owners.peer(m).slot();
            if (manifests[slot] != null) throw new IOException("重复的原生时区");
            manifests[slot] = m;
            if (m.state() == BlockBoxManifest.State.ARCHIVED) continue;
            if (m.state() != BlockBoxManifest.State.ACTIVE && m.state() != BlockBoxManifest.State.DEGRADED)
                throw new IOException("迁移中的归属尚未发布");
            assigned |= 1 << slot;
            if (m.state() == BlockBoxManifest.State.ACTIVE) live |= 1 << slot;
            spaces[slot] = m.bounds().playerSpace();
            if (spaces[slot] != m.bounds().terrain()) {
                var parts = new ArrayList<ZoneBounds>();
                for (var part : m.bounds().terrain().parts()) if (part.blockOnly()) parts.add(part);
                if (!parts.isEmpty()) work[slot] = ZoneBounds.union(parts);
            }
        }
        members = assigned;
        available = live;
        var stamps = new ArrayList<Lease>();
        for (int i=1;i<n;i++) {
            var m = manifests[i];
            stamps.add(new Lease(i,m.zoneId(),m.scopeEpoch(),m.layoutRevision(),m.state() == BlockBoxManifest.State.ACTIVE));
        }
        revision = new Revision(owners.worldId(),dimension,owners.revision(),stamps);
        peer = Integer.bitCount(members) == 2 ? Integer.numberOfTrailingZeros(members & ~1) : 0;
        if (peer != 0 || members == 1) {
            pages = Map.of();
            return;
        }
        var result = before == null ? new HashMap<Section,Page>() : new HashMap<>(before.pages);
        if (changes == null) {
            changes = new HashSet<>();
            for (int i=1;i<n;i++) if (spaces[i] != null) {
                var m = manifests[i];
                for (var slice : m.bounds().terrain().spatial().sections()) if (slice.count(true) > 0) changes.add(slice.section);
                changes.addAll(m.bounds().cells().sections());
                changes.addAll(m.aligned().sections());
            }
        }
        for (var key : changes) {
            var next = compile(key);
            if (next.players.ownerMask() == 1 && next.blocks.ownerMask() == 1) result.remove(key);
            else result.put(key,next);
        }
        pages = Collections.unmodifiableMap(result);
    }

    /** Apply a single committed manifest change. New terrain edits rebuild the
     * finite masks. A placement, release or retention only recompiles changed pages. */
    public OwnerAtlas update(BlockBoxManifest next,Revision expected) throws IOException {
        if (!revision.equals(expected)) throw new IOException("归属修订失效");
        var slot = owners.peer(next).slot();
        var old = manifests[slot];
        if (next.scopeEpoch() != old.scopeEpoch() || next.layoutRevision() < old.layoutRevision()
                || next.geometryRevision() < old.geometryRevision()
                || next.layoutRevision() == old.layoutRevision() && next.state() == old.state())
            throw new IOException("重复或过期的所有者修订");
        var list = new ArrayList<>(Arrays.asList(manifests).subList(1,manifests.length));
        list.set(slot-1,next);
        if (next.geometryRevision() != old.geometryRevision() || next.state() != old.state())
            return new OwnerAtlas(owners,revision.dimension(),list);
        if (old.bounds().terrain() != next.bounds().terrain()
                && !old.bounds().terrain().writeGeometry().equals(next.bounds().terrain().writeGeometry()))
            throw new IOException("单格修订不能更换区域");
        var changed = new HashSet<Section>();
        if (peer == 0) {
            changed.addAll(old.bounds().cells().xor(next.bounds().cells()).sections());
            changed.addAll(old.aligned().xor(next.aligned()).sections());
        }
        return new OwnerAtlas(owners,revision.dimension(),list,this,changed);
    }

    private static final int SIZE = ZoneSpatialIndex.CELLS;
    private static BitSet area(ZoneBounds shape,Section key) {
        if (shape.wholeColumnAt(key.x(),key.z())) {
            var full = new BitSet(SIZE);
            full.set(0,SIZE);
            return full;
        }
        var page = shape.spatial().slice(key);
        return page == null ? new BitSet() : page.mask(true);
    }

    private static void claim(BitSet[] layer,int owner,BitSet mask,Section key) throws IOException {
        if (mask.isEmpty()) return;
        for (int i=0;i<layer.length;i++) if (layer[i] != null && layer[i].intersects(mask))
            throw new IOException("区段内有重复归属 " + key);
        if (layer[owner] == null) layer[owner] = mask;
        else layer[owner].or(mask);
    }

    private static void overlay(BitSet[] below,BitSet[] above) {
        for (int i=0;i<above.length;i++) if (above[i] != null) {
            for (var cells : below) if (cells != null) cells.andNot(above[i]);
            if (below[i] == null) below[i] = above[i];
            else below[i].or(above[i]);
        }
    }

    private Page compile(Section key) throws IOException {
        var blocks = new BitSet[SectionOwners.SLOTS];
        var reservations = new BitSet[SectionOwners.SLOTS];
        var pins = new BitSet[SectionOwners.SLOTS];
        for (int slot=1;slot<manifests.length;slot++) if (spaces[slot] != null) {
            var m = manifests[slot];
            claim(blocks,slot,area(spaces[slot],key),key);
            if (work[slot] != null) claim(reservations,slot,area(work[slot],key),key);
            var cells = m.bounds().cells();
            if (!cells.sections().contains(key) && !m.aligned().sections().contains(key)) continue;
            var claimed = cells.mask(key);
            claimed.or(m.aligned().mask(key));
            var guest = m.bounds().spatial().slice(key);
            if (guest != null && guest.count(true) > 0) {
                var theirs = guest.mask(true);
                theirs.and(claimed);
                claimed.andNot(theirs);
                claim(pins,slot,theirs,key);
            }
            if (!claimed.isEmpty() && !heights[0].includes(key.y()))
                throw new IOException("主世界无法持有此高度的单格");
            claim(pins,0,claimed,key);
        }
        var players = SectionOwners.compose(blocks);
        overlay(blocks,reservations);
        overlay(blocks,pins);
        return new Page(players,SectionOwners.compose(blocks));
    }

    public int members() { return members; }
    public int available() { return available; }
    public Revision revision() { return revision; }
    public WorldOwners.Owner owner(int slot) { return owners.slots().get(slot); }

    public String scope(int slot) {
        if ((members & (1 << Objects.checkIndex(slot,manifests.length))) == 0)
            throw new IllegalArgumentException("未挂载的原生实例");
        return slot == 0 ? ZoneProtocol.MAIN : ZoneProtocol.scope(manifests[slot].zoneId());
    }

    public long epoch(String scope) {
        if (ZoneProtocol.MAIN.equals(scope)) return revision.directory();
        for (int i=1;i<manifests.length;i++) if ((available & (1 << i)) != 0 && scope(i).equals(scope))
            return manifests[i].scopeEpoch();
        return -1;
    }

    /** Multi-owner decisions depend on a vector of layout revisions. Acquire
     * those manifest locks in stable slot order only for the durable decision. */
    void ifCurrent(Path main,BlockBoxManifest.Checked action) throws IOException {
        owners.ifCurrent(main,() -> check(main,1,action));
    }

    private void check(Path main,int slot,BlockBoxManifest.Checked action) throws IOException {
        if (slot == manifests.length) action.run();
        else manifests[slot].ifCurrent(main,() -> check(main,slot+1,action));
    }

    public String origin(int x,int y,int z) {
        long p = ZoneCells.pack(x,y,z);
        for (int i=1;i<manifests.length;i++) if (spaces[i] != null && manifests[i].claimed(p))
            return manifests[i].bounds().retained().contains(p) ? "原位保留" : "手动放置";
        int owner = block(x,y,z);
        if (owner == player(x,y,z)) return "区域默认";
        if (owner != 0) {
            var part = manifests[owner].bounds().terrain().partAt(x,y,z);
            if (part != null && part.plotId() != null) return "子世界区域";
        }
        return "工作范围";
    }

    private int fallback(int cx,int cz) {
        for (int i=1;i<spaces.length;i++) if (spaces[i] != null && spaces[i].wholeColumnAt(cx,cz)) return i;
        return 0;
    }

    public int player(int x,int y,int z) {
        if (peer != 0) return spaces[peer].ownsBlock(x,y,z) ? peer : 0;
        var page = pages.get(new Section(x>>4,y>>4,z>>4));
        return page == null ? fallback(x>>4,z>>4) : page.players.get(ZoneSpatialIndex.local(x,y,z));
    }

    public int block(int x,int y,int z) {
        if (peer != 0) return manifests[peer].bounds().ownsBlock(x,y,z) ? peer : 0;
        var page = pages.get(new Section(x>>4,y>>4,z>>4));
        return page == null ? fallback(x>>4,z>>4) : page.blocks.get(ZoneSpatialIndex.local(x,y,z));
    }

    public SectionOwners blocks(Section key) {
        if (peer == 0) {
            var page = pages.get(key);
            return page == null ? SectionOwners.uniform(fallback(key.x(),key.z())) : page.blocks;
        }
        var b = manifests[peer].bounds();
        var masks = new BitSet[SectionOwners.SLOTS];
        if (b.wholeColumnAt(key.x(),key.z())) {
            masks[peer] = b.cells().mask(key);
            masks[peer].flip(0,SIZE);
        } else masks[peer] = area(b,key);
        return SectionOwners.compose(masks);
    }

    /** Decide exactly one destination. A local match stays in the native world.
     * Unknown, stale or offline ownership cannot fall through to another server. */
    public int route(Use use,int x,int y,int z,int connected,Revision expected) {
        if (!revision.equals(expected)) return UNAVAILABLE;
        int slot = use == Use.PLAYER ? player(x,y,z) : block(x,y,z);
        if ((connected & available & (1 << slot)) == 0
                || use != Use.PLAYER && !heights[slot].includes(y>>4)) return UNAVAILABLE;
        return slot;
    }

    /** Candidate block renderers only. This mask never suspends native simulation. */
    public int visible(Iterable<Section> keys,int viewer,int connected) {
        int remaining = available & connected & ~(1 << Objects.checkIndex(viewer,manifests.length));
        int visible = 0;
        for (var key : keys) {
            if (remaining == 0) break;
            int mask;
            if (peer != 0) {
                var relation = manifests[peer].bounds().classifySection(key.x(),key.y(),key.z());
                mask = relation == ZoneBounds.RegionRelation.OUTSIDE ? 1 : relation == ZoneBounds.RegionRelation.INSIDE
                    ? (1 << peer) : members;
            } else mask = blocks(key).ownerMask();
            for (int s=0; s<heights.length; s++) if ((remaining & mask & (1<<s)) != 0 && heights[s].includes(key.y())) {
                visible |= 1<<s;
                remaining &= ~(1<<s);
            }
        }
        return visible;
    }
}
