package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Persistent X/Z ownership. One leaf is a 32x32 Anvil region. A batch copies
 * the changed bitmaps and their directory paths only. Empty subtrees cost no
 * storage, and the native ownership lookup neither allocates nor takes a lock.
 */
public final class GeneratedColumns {
    private static final int ROOT = 1 << 21, REGION = 5, SIDE = 1 << REGION;
    private static final int WORDS = SIDE * SIDE / Long.SIZE;
    // Unprefixed region streams belong to the original -64..320 storage.
    // A legal region X can never equal this tag.
    private static final int HEIGHT_HEADER = 0x4e474301;
    public static final GeneratedColumns EMPTY = new GeneratedColumns(null,ZoneBounds.MIN_BOX_Y,ZoneBounds.MAX_BOX_Y);
    private final Node root;
    private final int minY, maxY;
    private volatile String encoded;

    private static final class Node {
        final Node[] children;
        final long[] bits;
        final int count;

        Node(Node[] children, long[] bits, int count) {
            this.children = children;
            this.bits = bits;
            this.count = count;
        }

        static Node leaf(long[] bits) {
            int count = 0;
            for (long word : bits) count += Long.bitCount(word);
            return count == 0 ? null : new Node(null, bits, count);
        }

        static Node branch(Node[] children) {
            int count = 0;
            for (var child : children) if (child != null) count = Math.addExact(count, child.count);
            return count == 0 ? null : new Node(children, null, count);
        }
    }

    private GeneratedColumns(Node root,int minY,int maxY) {
        this.root = root;
        this.minY = minY;
        this.maxY = maxY;
    }

    /** Storage is finite. The X/Z lease, including player crossings, remains unbounded. */
    public int minY() { return minY; }
    public int maxY() { return maxY; }
    boolean includes(int section) { return section >= (minY >> 4) && section < (maxY >> 4); }
    boolean stores(int cx,int sy,int cz) { return includes(sy) && contains(cx,cz); }

    private static void requireShortHeight(int floor,int ceiling) {
        if (floor != 0 || ceiling != 256) throw new IllegalArgumentException("无效生成列原生高度");
    }

    GeneratedColumns withHeight(int floor,int ceiling) {
        if (floor == minY && ceiling == maxY) return this;
        requireShortHeight(floor,ceiling);
        return isEmpty() ? this : new GeneratedColumns(root,floor,ceiling);
    }

    void requireCompatible(GeneratedColumns other) {
        if (!isEmpty() && !other.isEmpty() && (minY != other.minY || maxY != other.maxY))
            throw new IllegalArgumentException("生成列原生高度已变化");
    }

    public boolean isEmpty() { return root == null; }
    public int size() { return root == null ? 0 : root.count; }

    private static int slot(int x, int z, int shift) {
        return ((x + ROOT) >> shift & 3) | (((z + ROOT) >> shift & 3) << 2);
    }

    private static int bit(int x, int z) { return (x & 31) | ((z & 31) << REGION); }

    private static Node region(Node node, int x, int z) {
        for (int s = 21; node != null && s >= REGION; s -= 2) node = node.children[slot(x,z,s)];
        return node;
    }

    public boolean contains(int cx, int cz) {
        if (root == null || cx < -ChunkKey.LIMIT || cx >= ChunkKey.LIMIT
                || cz < -ChunkKey.LIMIT || cz >= ChunkKey.LIMIT) return false;
        var page = region(root,cx,cz);
        int n = bit(cx,cz);
        return page != null && (page.bits[n >> 6] & (1L << n)) != 0;
    }

    private static Node replace(Node node, int shift, int x, int z, Node leaf) {
        if (shift < REGION) return leaf;
        var children = node == null ? new Node[16] : node.children.clone();
        int i = slot(x,z,shift);
        children[i] = replace(children[i],shift-2,x,z,leaf);
        return Node.branch(children);
    }

    private record Region(int x, int z) {}

    public GeneratedColumns add(Collection<ChunkKey> columns) {
        var edits = new HashMap<Region,long[]>();
        for (var c : columns) {
            if (contains(c.x,c.z)) continue;
            var key = new Region(c.x & -SIDE,c.z & -SIDE);
            var bits = edits.computeIfAbsent(key,k -> {
                var old = region(root,k.x(),k.z());
                return old == null ? new long[WORDS] : old.bits.clone();
            });
            int n = bit(c.x,c.z);
            bits[n >> 6] |= 1L << n;
        }
        if (edits.isEmpty()) return this;
        Node next = root;
        for (var entry : edits.entrySet()) {
            var key = entry.getKey();
            next = replace(next,21,key.x(),key.z(),Node.leaf(entry.getValue()));
        }
        return new GeneratedColumns(next,minY,maxY);
    }

    public GeneratedColumns remove(int cx, int cz) {
        if (!contains(cx,cz)) return this;
        var bits = region(root,cx,cz).bits.clone();
        int n = bit(cx,cz);
        bits[n >> 6] &= ~(1L << n);
        Node next = replace(root,21,cx,cz,Node.leaf(bits));
        return next == null ? EMPTY : new GeneratedColumns(next,minY,maxY);
    }

    /** An ordered channel can transmit and apply the same reversible patch. */
    public GeneratedColumns xor(GeneratedColumns other) {
        if (isEmpty()) return other;
        if (other.isEmpty()) return this;
        requireCompatible(other);
        Node next = xor(root,other.root);
        return next == null ? EMPTY : new GeneratedColumns(next,minY,maxY);
    }

    private static Node xor(Node a, Node b) {
        if (a == b) return null;
        if (a == null || b == null) return a == null ? b : a;
        if (a.bits != null) {
            var bits = new long[WORDS];
            for (int i = 0; i < WORDS; i++) bits[i] = a.bits[i] ^ b.bits[i];
            return Node.leaf(bits);
        }
        var children = new Node[16];
        for (int i = 0; i < children.length; i++) children[i] = xor(a.children[i],b.children[i]);
        return Node.branch(children);
    }

    private static boolean equal(Node a, Node b) {
        if (a == b) return true;
        if (a == null || b == null || a.count != b.count) return false;
        if (a.bits != null) return Arrays.equals(a.bits,b.bits);
        for (int i = 0; i < 16; i++) if (!equal(a.children[i],b.children[i])) return false;
        return true;
    }

    @Override public boolean equals(Object obj) {
        return obj instanceof GeneratedColumns other && minY == other.minY && maxY == other.maxY && equal(root,other.root);
    }
    @Override public int hashCode() { return 31*size() + minY; }

    @FunctionalInterface public interface Visitor { void accept(int cx, int cz); }
    @FunctionalInterface private interface RegionVisitor { void visit(int x, int z, long[] bits); }
    @FunctionalInterface interface Test { boolean matches(int cx, int cz); }

    public boolean intersects(int minX, int minZ, int maxX, int maxZ) {
        return intersects(minX,minZ,maxX,maxZ,null);
    }

    boolean intersects(int minX, int minZ, int maxX, int maxZ, Test test) {
        if (root == null || minX >= maxX || minZ >= maxZ) return false;
        if (minX == maxX-1 && minZ == maxZ-1)
            return contains(minX,minZ) && (test == null || test.matches(minX,minZ));
        return intersects(root,21,-ROOT,-ROOT,minX,minZ,maxX,maxZ,test);
    }

    private static boolean intersects(Node node, int shift, int x, int z, int minX, int minZ, int maxX, int maxZ,
                                      Test test) {
        if (node.bits != null) {
            int left = Math.max(minX-x,0), right = Math.min(maxX-x,SIDE);
            int mask = (-1 << left) & (-1 >>> (SIDE-right));
            for (int row = Math.max(minZ-z,0); row < Math.min(maxZ-z,SIDE); row++) {
                int occupied = mask & (int)(node.bits[row >> 1] >>> ((row & 1) << 5));
                if (test == null && occupied != 0) return true;
                for (; occupied != 0; occupied &= occupied-1)
                    if (test.matches(x + Integer.numberOfTrailingZeros(occupied),z + row)) return true;
            }
            return false;
        }
        int width = 1 << shift;
        for (int i = 0; i < 16; i++) if (node.children[i] != null) {
            int west = x + ((i & 3) << shift), north = z + ((i >> 2) << shift);
            if (west < maxX && north < maxZ && west + width > minX && north + width > minZ
                    && intersects(node.children[i],shift-2,west,north,minX,minZ,maxX,maxZ,test)) return true;
        }
        return false;
    }

    /** Nearest point of opposite ownership. Skip solid subtrees when inside
     * and empty subtrees outside, so internal chunk seams are never surfaces. */
    double distance(double x, double z) {
        if (root == null) return Double.POSITIVE_INFINITY;
        int cx = (int)Math.floor(x/16), cz = (int)Math.floor(z/16);
        return 16 * Math.sqrt(nearest(root,21,-ROOT,-ROOT,x/16,z/16,cx,cz,contains(cx,cz),Double.POSITIVE_INFINITY));
    }

    private static double nearest(Node node, int shift, int x, int z, double px, double pz, int cx, int cz,
                                  boolean inside, double best) {
        if (node.bits != null) {
            for (int row = 0; row < SIDE; row++) {
                double dz = Math.max(0,Math.max(z+row-pz,pz-z-row-1));
                if (dz*dz >= best) continue;
                int word = (int)(node.bits[row >> 1] >>> ((row & 1) << 5));
                if (inside) word = ~word;
                int split = Math.min(31,Math.max(0,cx-x));
                int left = word & (-1 >>> (31-split)), right = word & (-1 << split);
                double dx = Double.POSITIVE_INFINITY;
                if (left != 0 && cx >= x) dx = Math.max(0,px-x-32+Integer.numberOfLeadingZeros(left));
                if (right != 0 && cx < x+SIDE) dx = Math.min(dx,Math.max(0,x+Integer.numberOfTrailingZeros(right)-px));
                best = Math.min(best,dx*dx+dz*dz);
            }
            return best;
        }
        int width = 1 << shift;
        int first = slot(cx,cz,shift);
        for (int n = 0; n < 16; n++) {
            int i = n ^ first;
            var child = node.children[i];
            if (!inside && child == null || inside && child != null && child.count == (long)width*width) continue;
            int west = x + ((i & 3) << shift), north = z + ((i >> 2) << shift);
            double dx = Math.max(0,Math.max(west-px,px-west-width));
            double dz = Math.max(0,Math.max(north-pz,pz-north-width));
            double lower = dx*dx+dz*dz;
            if (lower < best)
                best = child == null ? lower : nearest(child,shift-2,west,north,px,pz,cx,cz,inside,best);
        }
        return best;
    }

    /** Visits a half-open rectangle of chunk coordinates, skipping entire empty regions. */
    public void forEach(int minX, int minZ, int maxX, int maxZ, Visitor visitor) {
        if (root == null || minX >= maxX || minZ >= maxZ) return;
        visit(root,21,-ROOT,-ROOT,minX,minZ,maxX,maxZ,(x,z,bits) -> {
            for (int i = 0; i < WORDS; i++) for (long word = bits[i]; word != 0; word &= word - 1) {
                int bit = (i << 6) + Long.numberOfTrailingZeros(word);
                int cx = x + (bit & 31), cz = z + (bit >> REGION);
                if (cx >= minX && cx < maxX && cz >= minZ && cz < maxZ) visitor.accept(cx,cz);
            }
        });
    }

    /** Visit only intersected branches for long movement and unbounded rays. */
    void along(double x, double z, double dx, double dz, double limit, Visitor visitor) {
        if (root == null) return;
        double endX = x + dx*limit, endZ = z + dz*limit;
        if (Math.abs(endX-x) + Math.abs(endZ-z) <= 128) {
            forEach(ZoneBounds.chunk(Math.min(x,endX)),ZoneBounds.chunk(Math.min(z,endZ)),
                ZoneBounds.chunk(Math.max(x,endX))+1,ZoneBounds.chunk(Math.max(z,endZ))+1,visitor);
        } else along(root,21,-ROOT,-ROOT,x,z,dx,dz,limit,visitor);
    }

    private static boolean hit(int cx, int cz, int side, double x, double z, double dx, double dz, double limit) {
        double left = cx*16.0, right = (cx+side)*16.0, north = cz*16.0, south = (cz+side)*16.0;
        double start = 0, end = limit;
        if (dx == 0) {
            if (x < left || x >= right) return false;
        } else {
            start = Math.max(start,((dx > 0 ? left : right)-x)/dx);
            end = Math.min(end,((dx > 0 ? right : left)-x)/dx);
        }
        if (dz == 0) return z >= north && z < south && start <= end;
        return Math.max(start,((dz > 0 ? north : south)-z)/dz) <= Math.min(end,((dz > 0 ? south : north)-z)/dz);
    }

    private static void along(Node node, int shift, int west, int north, double x, double z,
                              double dx, double dz, double limit, Visitor visitor) {
        if (node.bits != null) {
            for (int i = 0; i < WORDS; i++) for (long w = node.bits[i]; w != 0; w &= w-1) {
                int n = (i << 6) + Long.numberOfTrailingZeros(w);
                int cx = west + (n & 31), cz = north + (n >> REGION);
                if (hit(cx,cz,1,x,z,dx,dz,limit)) visitor.accept(cx,cz);
            }
            return;
        }
        for (int i = 0; i < 16; i++) if (node.children[i] != null) {
            int cx = west + ((i & 3) << shift), cz = north + ((i >> 2) << shift);
            if (hit(cx,cz,1 << shift,x,z,dx,dz,limit))
                along(node.children[i],shift-2,cx,cz,x,z,dx,dz,limit,visitor);
        }
    }

    private static void visit(Node node, int shift, int x, int z, int minX, int minZ, int maxX, int maxZ,
                              RegionVisitor visitor) {
        if (node.bits != null) {
            visitor.visit(x,z,node.bits);
            return;
        }
        int width = 1 << shift;
        for (int i = 0; i < 16; i++) if (node.children[i] != null) {
            int west = x + ((i & 3) << shift), north = z + ((i >> 2) << shift);
            if (west < maxX && north < maxZ && west + width > minX && north + width > minZ)
                visit(node.children[i],shift-2,west,north,minX,minZ,maxX,maxZ,visitor);
        }
    }

    public ChunkKey first() { return at(0); }

    public ChunkKey at(int rank) {
        if (rank < 0 || rank >= size()) throw new NoSuchElementException();
        int x = -ROOT, z = -ROOT;
        var node = root;
        for (int s = 21; s >= REGION; s -= 2) {
            for (int i = 0; i < 16; i++) if (node.children[i] != null) {
                if (rank < node.children[i].count) {
                    x += (i & 3) << s;
                    z += (i >> 2) << s;
                    node = node.children[i];
                    break;
                }
                rank -= node.children[i].count;
            }
        }
        for (int i = 0; i < WORDS; i++) {
            long word = node.bits[i];
            if (rank < Long.bitCount(word)) {
                while (rank-- > 0) word &= word - 1;
                int bit = (i << 6) + Long.numberOfTrailingZeros(word);
                return new ChunkKey(x + (bit & 31),z + (bit >> REGION));
            }
            rank -= Long.bitCount(word);
        }
        throw new AssertionError();
    }

    public Set<ChunkKey> columns() {
        return new AbstractSet<>() {
            @Override public int size() { return GeneratedColumns.this.size(); }
            @Override public boolean contains(Object o) {
                return o instanceof ChunkKey c && GeneratedColumns.this.contains(c.x,c.z);
            }
            @Override public Iterator<ChunkKey> iterator() {
                return new Iterator<>() {
                    int rank;
                    @Override public boolean hasNext() { return rank < size(); }
                    @Override public ChunkKey next() { return at(rank++); }
                };
            }
        };
    }

    /** Directory order is stable. Skip zero words and use a single marker for a full region. */
    public String encode() {
        var ready = encoded;
        if (ready != null) return ready;
        if (isEmpty()) return "";
        var out = new ByteArrayOutputStream();
        var buffer = ByteBuffer.allocate(10 + WORDS * 8);
        if (minY != ZoneBounds.MIN_BOX_Y || maxY != ZoneBounds.MAX_BOX_Y) {
            buffer.putInt(HEIGHT_HEADER).putShort((short)minY).putShort((short)maxY);
            out.write(buffer.array(),0,buffer.position());
        }
        visit(root,21,-ROOT,-ROOT,-ROOT,-ROOT,ROOT,ROOT,(x,z,bits) -> {
            int mask = 0;
            boolean full = true;
            for (int i = 0; i < WORDS; i++) {
                if (bits[i] != 0) mask |= 1 << i;
                if (bits[i] != -1L) full = false;
            }
            buffer.clear();
            buffer.putInt(x).putInt(z).putShort((short)(full ? 0 : mask));
            if (!full) for (long word : bits) if (word != 0) buffer.putLong(word);
            out.write(buffer.array(),0,buffer.position());
        });
        return encoded = Base64.getEncoder().encodeToString(out.toByteArray());
    }

    public static GeneratedColumns decode(String data) {
        if (data.isEmpty()) return EMPTY;
        var in = ByteBuffer.wrap(Base64.getDecoder().decode(data));
        int floor = ZoneBounds.MIN_BOX_Y, ceiling = ZoneBounds.MAX_BOX_Y;
        if (in.remaining() >= 4 && in.getInt(0) == HEIGHT_HEADER) {
            if (in.remaining() < 18) throw new IllegalArgumentException("生成列高度记录不完整");
            in.position(4);
            floor = in.getShort();
            ceiling = in.getShort();
            requireShortHeight(floor,ceiling);
        }
        Node root = null;
        while (in.hasRemaining()) {
            if (in.remaining() < 10) throw new IllegalArgumentException("生成列记录不完整");
            int x = in.getInt(), z = in.getInt(), mask = in.getShort() & 65535;
            if (((x | z) & 31) != 0 || x < -ChunkKey.LIMIT - 31 || x >= ChunkKey.LIMIT
                    || z < -ChunkKey.LIMIT - 31 || z >= ChunkKey.LIMIT || region(root,x,z) != null
                    || in.remaining() < Long.BYTES * Integer.bitCount(mask))
                throw new IllegalArgumentException("生成列区域重复、越界或不完整");
            long[] bits = new long[WORDS];
            if (mask == 0) Arrays.fill(bits,-1L);
            else for (int i = 0; i < WORDS; i++) if ((mask & (1 << i)) != 0) {
                bits[i] = in.getLong();
                if (bits[i] == 0) throw new IllegalArgumentException("无效的生成列位图");
            }
            if (x < -ChunkKey.LIMIT || x + SIDE > ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z + SIDE > ChunkKey.LIMIT) {
                for (int i = 0; i < WORDS; i++) for (long w = bits[i]; w != 0; w &= w - 1) {
                    int n = (i << 6) + Long.numberOfTrailingZeros(w);
                    new ChunkKey(x + (n & 31),z + (n >> REGION));
                }
            }
            root = replace(root,21,x,z,Node.leaf(bits));
        }
        return new GeneratedColumns(root,floor,ceiling);
    }
}
