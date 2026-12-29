package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.*;
import java.util.*;
import java.util.function.LongPredicate;

/** Immutable override pages. Native state and private data never enter an ownership page. */
public final class ZoneCells {
    /** Per action/receipt budget only. Dense terrain is bounded by the section grid, not this number. */
    public static final int LIMIT = 4096;
    private static final int PAGE_CELLS = ZoneSpatialIndex.CELLS;
    private static final int MAX_PAGES = ZoneBounds.MAX_COLUMNS * ((ZoneBounds.MAX_BOX_Y - ZoneBounds.MIN_BOX_Y) >> 4);
    public static final int MAX_BINARY_BYTES = 6 + MAX_PAGES * (11 + PAGE_CELLS / 8);
    private static final int FORMAT = 0x4e430201;
    private static final Comparator<Section> ORDER = Comparator.comparingInt(Section::x)
        .thenComparingInt(Section::z).thenComparingInt(Section::y);
    public static final ZoneCells EMPTY = new ZoneCells(Map.of(), 0);

    private final Map<Section,Integer> pages;
    private final SectionOwners[] contents;
    // A token, never a parent reference. Long edit histories cannot pin old maps.
    private final Object token = new Object();
    private final Object previous;
    private final List<Section> modified;
    private final int size;
    private volatile String encoded;

    private ZoneCells(Map<Section, SectionOwners> pages, int size) {
        if (pages.size() > MAX_PAGES || size > MAX_PAGES * PAGE_CELLS || size < 0) throw new IllegalArgumentException("单方块时区范围超限");
        var indices = new LinkedHashMap<Section,Integer>();
        contents = new SectionOwners[pages.size()];
        for (var entry : pages.entrySet()) {
            contents[indices.size()] = entry.getValue();
            indices.put(entry.getKey(),indices.size());
        }
        this.pages = Collections.unmodifiableMap(indices);
        this.previous = null;
        this.modified = null;
        this.size = size;
    }

    private ZoneCells(ZoneCells base,Map<Section,BitSet> edits,int count) {
        pages = base.pages;
        contents = base.contents.clone();
        for (var entry : edits.entrySet()) contents[pages.get(entry.getKey())] = SectionOwners.binary(entry.getValue());
        previous = base.token;
        modified = List.copyOf(edits.keySet());
        size = count;
    }

    /** When both views share the same directory, only these keys can differ. */
    List<Section> modifiedFrom(ZoneCells base) {
        if (base.token == previous) return modified;
        if (token == base.previous) return base.modified;
        return null;
    }

    public static long pack(int x, int y, int z) {
        if (y < ZoneBounds.MIN_BOX_Y || y >= ZoneBounds.MAX_BOX_Y || x < -ChunkKey.LIMIT * 16
            || z < -ChunkKey.LIMIT * 16 || x >= ChunkKey.LIMIT * 16 || z >= ChunkKey.LIMIT * 16)
            throw new IllegalArgumentException("单方块时区坐标越界");
        return ((long) x & 0x3ffffffL) << 38 | ((long) z & 0x3ffffffL) << 12 | (y & 4095);
    }

    public static int x(long p) { return (int) (p >> 38); }
    public static int y(long p) { return (int) (p << 52 >> 52); }
    public static int z(long p) { return (int) (p << 26 >> 38); }

    static Section section(long p) { return new Section(x(p) >> 4, y(p) >> 4, z(p) >> 4); }
    static int index(long p) { return ZoneSpatialIndex.local(x(p), y(p), z(p)); }
    static long position(Section key, int i) { return pack(key.blockX(i), key.blockY(i), key.blockZ(i)); }

    public int size() { return size; }
    public boolean isEmpty() { return size == 0; }
    public boolean contains(long p) {
        if (size == 0) return false;
        return page(section(p)).get(index(p)) == 1;
    }

    public Set<Section> sections() { return pages.keySet(); }
    SectionOwners page(Section key) {
        Integer slot = pages.get(key);
        return slot == null ? SectionOwners.uniform(0) : contents[slot];
    }

    public BitSet mask(Section key) { return page(key).mask(1); }

    public boolean coveredBy(ZoneBounds area) {
        var index = area.spatial();
        for (var key : sections()) {
            var slice = index.slice(key);
            if (slice == null && area.generated().stores(key.x(),key.y(),key.z())) continue;
            if (slice == null || slice.count(true) < page(key).count(1)) return false;
            if (slice.count(true) == PAGE_CELLS) continue;
            var left = mask(key);
            left.andNot(slice.mask(true));
            if (!left.isEmpty()) return false;
        }
        return true;
    }

    public boolean exceedsChanges(ZoneCells other, int limit) {
        if (this == other) return false;
        if (Math.abs(size - other.size) > limit) return true;
        var edits = modifiedFrom(other);
        for (var key : edits == null ? sections() : edits) {
            if (page(key).equals(other.page(key))) continue;
            var delta = mask(key);
            delta.xor(other.mask(key));
            limit -= delta.cardinality();
            if (limit < 0) return true;
        }
        if (edits != null) return false;
        for (var key : other.sections()) if (!pages.containsKey(key)) {
            limit -= other.page(key).count(1);
            if (limit < 0) return true;
        }
        return false;
    }

    /** Use only for APIs requiring a sorted snapshot, not for per-frame or per-cell access. */
    public long[] positions() {
        long[] result = new long[size];
        int at = 0;
        for (var key : sections()) {
            var mask = page(key).mask(1);
            for (int i = mask.nextSetBit(0); i != -1; i = mask.nextSetBit(i + 1)) result[at++] = position(key,i);
        }
        Arrays.sort(result);
        return result;
    }

    public static final class Builder {
        private final ZoneCells base;
        private final Map<Section, BitSet> edits = new LinkedHashMap<>();
        private int count;

        public Builder() { this(EMPTY); }
        public Builder(ZoneCells base) { this.base = base; count = base.size; }
        public int size() { return count; }

        public boolean contains(long p) {
            BitSet mask = edits.get(section(p));
            return mask != null ? mask.get(index(p)) : base.contains(p);
        }

        public void set(long p, boolean value) {
            pack(x(p), y(p), z(p));
            BitSet bits = edits.computeIfAbsent(section(p), key -> base.page(key).mask(1));
            int i = index(p);
            if (bits.get(i) != value) {
                bits.set(i, value);
                count += value ? 1 : -1;
            }
        }

        void put(Section key, BitSet bits) {
            BitSet old = edits.put(key, bits);
            count += bits.cardinality() - (old == null ? base.page(key).count(1) : old.cardinality());
        }

        public ZoneCells build() {
            if (edits.isEmpty()) return base;
            if (count == 0) return EMPTY;
            boolean stable = true;
            for (var entry : edits.entrySet()) if (entry.getValue().isEmpty() || !base.pages.containsKey(entry.getKey())) {
                stable = false;
                break;
            }
            if (stable) return new ZoneCells(base,edits,count);
            var next = new LinkedHashMap<Section,SectionOwners>();
            for (var key : base.sections()) next.put(key,base.page(key));
            for (var entry : edits.entrySet()) {
                if (entry.getValue().isEmpty()) next.remove(entry.getKey());
                else next.put(entry.getKey(), SectionOwners.binary(entry.getValue()));
            }
            return new ZoneCells(next, count);
        }
    }

    public ZoneCells with(long p, boolean present) {
        pack(x(p), y(p), z(p));
        if (present == contains(p)) return this;
        var builder = new Builder(this);
        builder.set(p,present);
        return builder.build();
    }

    /** Changes are ordered by packed position and include each modified cell once. */
    public record Change(long position, boolean present) {
        public Change { pack(x(position), y(position), z(position)); }
    }

    public List<Change> changesTo(ZoneCells next) {
        if (this == next) return List.of();
        var changes = new ArrayList<Change>();
        var edits = modifiedFrom(next);
        for (var key : edits == null ? sections() : edits) changes(changes, key, page(key), next.page(key));
        if (edits == null) for (var key : next.sections()) if (!pages.containsKey(key))
            changes(changes, key, SectionOwners.uniform(0), next.page(key));
        changes.sort(Comparator.comparingLong(Change::position));
        return List.copyOf(changes);
    }

    private static void changes(List<Change> result, Section key, SectionOwners a, SectionOwners b) {
        if (a.equals(b)) return;
        var diff = a.mask(1);
        diff.xor(b.mask(1));
        for (int i = diff.nextSetBit(0); i != -1; i = diff.nextSetBit(i+1))
            result.add(new Change(position(key,i), b.get(i) != 0));
    }

    public ZoneCells apply(List<Change> changes) {
        if (changes.isEmpty()) return this;
        var builder = new Builder(this);
        long previous = Long.MIN_VALUE;
        for (var change : changes) {
            long p = change.position;
            if (p <= previous) throw new IllegalArgumentException("Unordered single-block changes");
            if (change.present == contains(p)) throw new IllegalArgumentException("Wrong cell patch base");
            builder.set(p,change.present);
            previous = p;
        }
        return builder.build();
    }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof ZoneCells set) || size != set.size || pages.size() != set.pages.size()) return false;
        if (pages == set.pages) return Arrays.equals(contents,set.contents);
        for (var key : sections()) if (!page(key).equals(set.page(key))) return false;
        return true;
    }

    @Override public int hashCode() {
        int result = 0;
        for (var key : sections()) result += key.hashCode() ^ page(key).hashCode();
        return result;
    }

    /** Canonical section order. A full page has no per-position payload. */
    public String encode() {
        if (size == 0) return "";
        var cached = encoded;
        if (cached != null) return cached;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(FORMAT);
            out.writeShort(pages.size());
            var keys = new ArrayList<>(sections());
            keys.sort(ORDER);
            for (var key : keys) {
                out.writeLong(position(key, 0));
                var page = page(key);
                int count = page.count(1);
                out.writeShort(count);
                if (count == PAGE_CELLS) continue;
                if (count >= PAGE_CELLS / 16) page.write(out);
                else {
                    var mask = page.mask(1);
                    for (int i = mask.nextSetBit(0); i != -1; i = mask.nextSetBit(i+1)) out.writeShort(i);
                }
            }
        } catch (IOException impossible) { throw new AssertionError(impossible); }
        return encoded = Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    public static ZoneCells decode(String encoded) {
        if (encoded.isEmpty()) return EMPTY;
        if (encoded.length() > (MAX_BINARY_BYTES + 2) / 3 * 4)
            throw new IllegalArgumentException("单方块时区数据超限");
        var pages = new LinkedHashMap<Section, SectionOwners>();
        int count = 0;
        try (var in = new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
            if (in.readInt() != FORMAT) throw new IOException("Unsupported ownership format");
            int number = in.readUnsignedShort();
            if (number == 0 || number > MAX_PAGES) throw new IOException("Invalid ownership page count");
            Section last = null;
            for (int n = 0; n < number; n++) {
                long p = in.readLong();
                Section key = section(p);
                if (position(key, 0) != p || last != null && ORDER.compare(last, key) >= 0)
                    throw new IOException("Misaligned or unordered ownership page");
                last = key;
                int cells = in.readUnsignedShort();
                if (cells == 0 || cells > PAGE_CELLS) throw new IOException("Invalid ownership count");
                count += cells;
                SectionOwners page;
                if (cells == PAGE_CELLS) page = SectionOwners.uniform(1);
                else if (cells >= PAGE_CELLS / 16) {
                    page = SectionOwners.read(in);
                    if (page.ownerMask() != 3 || page.count(1) != cells) throw new IOException("Invalid ownership mask");
                } else {
                    var mask = new BitSet();
                    int previous = -1;
                    for (int i = 0; i < cells; i++) {
                        int index = in.readUnsignedShort();
                        if (index <= previous || index >= PAGE_CELLS) throw new IOException("Invalid ownership run");
                        mask.set(index);
                        previous = index;
                    }
                    page = SectionOwners.binary(mask);
                }
                pages.put(key, page);
            }
            if (in.read() != -1) throw new IOException("Trailing ownership bytes");
        } catch (IOException invalid) { throw new IllegalArgumentException("单方块时区数据无效", invalid); }
        return new ZoneCells(pages,count);
    }

    public ZoneCells filter(LongPredicate keep) {
        if (isEmpty()) return this;
        var builder = new Builder(this);
        for (var key : sections()) {
            var mask = page(key).mask(1);
            for (int i = mask.nextSetBit(0); i != -1; i = mask.nextSetBit(i+1)) {
                long p = position(key,i);
                if (!keep.test(p)) builder.set(p,false);
            }
        }
        return builder.build();
    }

    public ZoneCells union(ZoneCells other) {
        if (other.isEmpty() || other == this) return this;
        if (isEmpty()) return other;
        var builder = new Builder(this);
        for (var key : other.sections()) {
            var mask = page(key).mask(1);
            mask.or(other.page(key).mask(1));
            builder.put(key,mask);
        }
        return builder.build();
    }

    public ZoneCells subtract(ZoneCells other) {
        if (other == this) return EMPTY;
        if (other.isEmpty() || isEmpty()) return this;
        var builder = new Builder(this);
        for (var key : other.sections()) if (pages.containsKey(key)) {
            var mask = mask(key);
            mask.andNot(other.mask(key));
            builder.put(key,mask);
        }
        return builder.build();
    }

    /** Page-wise difference. Applying the same difference to either side yields the other side. */
    public ZoneCells xor(ZoneCells other) {
        var delta = xorIfFits(other);
        if (delta == null) throw new IllegalArgumentException("单方块时区范围超限");
        return delta;
    }

    /** Two valid layouts may span more pages together than a single encoded layer. */
    public ZoneCells xorIfFits(ZoneCells other) {
        if (other == this) return EMPTY;
        if (isEmpty()) return other;
        if (other.isEmpty()) return this;
        var result = new LinkedHashMap<Section,SectionOwners>();
        int total = 0;
        var edits = modifiedFrom(other);
        for (var key : edits == null ? sections() : edits) {
            var value = page(key);
            if (other.pages.containsKey(key)) {
                if (value.equals(other.page(key))) continue;
                var changed = mask(key);
                changed.xor(other.mask(key));
                value = SectionOwners.binary(changed);
            }
            result.put(key,value);
            total += value.count(1);
        }
        if (edits == null) for (var key : other.sections()) if (!pages.containsKey(key)) {
            result.put(key,other.page(key));
            total += other.page(key).count(1);
        }
        if (result.size() > MAX_PAGES) return null;
        return total == 0 ? EMPTY : new ZoneCells(result,total);
    }

    public ZoneCells intersect(ZoneCells other) {
        if (other == this || isEmpty()) return this;
        if (other.isEmpty()) return EMPTY;
        var builder = new Builder(this);
        var edits = modifiedFrom(other);
        for (var key : edits == null ? sections() : edits) {
            if (page(key).equals(other.page(key))) continue;
            var mask = page(key).mask(1);
            mask.and(other.page(key).mask(1));
            if (mask.cardinality() != page(key).count(1)) builder.put(key,mask);
        }
        return builder.size() == other.size ? other : builder.build();
    }

    /** Intersect a durable layer with a finite selection without enumerating its voxels. */
    public ZoneCells inside(ZoneBounds area) {
        if (isEmpty() || area.empty()) return EMPTY;
        var builder = new Builder();
        var index = area.spatial();
        for (var key : sections()) {
            var slice = index.slice(key);
            if (slice == null && area.generated().stores(key.x(),key.y(),key.z())) {
                builder.put(key,mask(key));
                continue;
            }
            if (slice == null || slice.count(true) == 0) continue;
            var mask = mask(key);
            if (slice.count(true) != PAGE_CELLS) mask.and(slice.mask(true));
            if (!mask.isEmpty()) builder.put(key,mask);
        }
        return builder.size() == size ? this : builder.build();
    }

    public boolean overlaps(ZoneCells other) {
        if (other.isEmpty() || isEmpty()) return false;
        if (other.pages.size() < pages.size()) return other.overlaps(this);
        for (var key : sections()) if (other.pages.containsKey(key) && mask(key).intersects(other.mask(key))) return true;
        return false;
    }

    public boolean subsetOf(ZoneCells other) {
        if (this == other || isEmpty()) return true;
        if (size > other.size) return false;
        var edits = modifiedFrom(other);
        for (var key : edits == null ? sections() : edits) {
            if (page(key).equals(other.page(key))) continue;
            var missing = mask(key);
            missing.andNot(other.mask(key));
            if (!missing.isEmpty()) return false;
        }
        return true;
    }

    public boolean overlaps(ZoneBounds area) {
        for (var key : sections()) {
            var slice = area.spatial().slice(key);
            if (slice == null && area.generated().stores(key.x(),key.y(),key.z())) return true;
            if (slice != null && page(key).mask(1).intersects(slice.mask(true))) return true;
        }
        return false;
    }
}
