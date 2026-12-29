package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Native terrain batches use one local palette per section. A word contains a palette index and
 * the 12 projection bits. Adapters supply their native NBT lists and resolve registry entries.
 * Resolve and validate the entire batch before the destination can inspect or install any cell.
 */
public final class TerrainPages<S> {
    public static final int FORMAT = 4;
    public static final int SIZE = ZoneSpatialIndex.CELLS;
    private static final int BITS = 12, MASK = (1 << BITS) - 1;
    static int paletteIndex(int word) { return word >>> BITS; }

    @FunctionalInterface public interface Sink<S> {
        void append(MigrationGrid.Page page, List<S> palette, int[] data) throws IOException;
    }

    public static final class Writer<S> {
        private final MigrationGrid grid;
        private final Sink<S> sink;
        private final Map<S,Integer> ids = new HashMap<>();
        private final List<S> palette = new ArrayList<>();
        private int offset, number;
        private int[] words;

        public Writer(MigrationGrid grid, Sink<S> sink) {
            if (grid.size() <= 0) throw new IllegalArgumentException("Empty migration");
            this.grid = grid;
            this.sink = Objects.requireNonNull(sink);
        }

        public void add(S state, int flags) throws IOException {
            if (offset >= grid.size() || state == null) throw new IOException("原生搬迁格数或方块无效");
            validate(flags);
            var page = grid.pages().get(number);
            int local = offset - page.offset();
            if (local == 0) {
                words = new int[page.size()];
                ids.clear();
                palette.clear();
            }
            Integer id = ids.get(state);
            if (id == null) {
                id = palette.size();
                ids.put(state, id);
                palette.add(state);
            }
            words[local] = id << BITS | flags;
            offset++;
            if (local + 1 == words.length) {
                sink.append(page, List.copyOf(palette), words);
                number++;
            }
        }

        public void finish() {
            if (offset != grid.size() || number != grid.pages().size()) throw new IllegalStateException("Incomplete migration");
        }
    }

    @FunctionalInterface public interface Registry<S> {
        /** Null indicates a missing native state. The caller must retain the cell on the original owner. */
        S resolve(int id) throws IOException;
    }

    public record Input<S>(int[] data, int paletteSize, Registry<S> registry) {}
    @FunctionalInterface public interface Source<S> {
        Input<S> page(int number, MigrationGrid.Page page) throws IOException;
    }
    private record Page<S>(int[] data, List<S> palette) {}
    private final List<Page<S>> pages;
    private final MigrationGrid grid;
    private TerrainPages(MigrationGrid grid,List<Page<S>> pages) { this.grid = grid; this.pages = pages; }

    public static <S> TerrainPages<S> read(MigrationGrid grid, int format, int pageCount, Source<S> source) throws IOException {
        if (grid.size() <= 0 || format != FORMAT || pageCount != grid.pages().size())
            throw new IOException("原生搬迁暂存格式或页数不符");
        var pages = new ArrayList<Page<S>>(pageCount);
        for (int n = 0; n < pageCount; n++) {
            var address = grid.pages().get(n);
            var input = source.page(n, address);
            var words = input.data();
            if (words.length != address.size() || input.paletteSize() < 1 || input.paletteSize() > words.length)
                throw new IOException("原生搬迁页长度或调色板无效");
            for (int word : words) {
                if ((word >>> BITS) >= input.paletteSize()) throw new IOException("原生搬迁方块编号越界");
                validate(word & MASK);
            }
            var palette = new ArrayList<S>(input.paletteSize());
            for (int i = 0; i < input.paletteSize(); i++) palette.add(input.registry().resolve(i));
            pages.add(new Page<>(words, palette));
        }
        return new TerrainPages<>(grid,pages);
    }

    private int word(int number,int index) {
        return pages.get(number).data()[index - grid.pages().get(number).offset()];
    }

    public int id(int index) { return word(grid.number(index),index) >>> BITS; }
    public S state(int index) {
        int number = grid.number(index);
        return pages.get(number).palette().get(word(number,index) >>> BITS);
    }
    public int proxy(int index) { return word(grid.number(index),index) & MASK; }

    /** Source exclusions occupy placeholder slots and must not count as transferred air. */
    public static int[] frequencies(int[] words,int size,int offset,java.util.function.IntPredicate skipped) throws IOException {
        if (size <= 0 || size > words.length || words.length > SIZE) throw new IOException("无效调色板大小");
        int[] counts = new int[size];
        for (int i=0; i<words.length; i++) {
            int id = words[i] >>> BITS;
            if (id >= size) throw new IOException("无效调色板引用");
            if (!skipped.test(offset+i)) counts[id]++;
        }
        return counts;
    }

    private static void validate(int flags) throws IOException {
        try { ProxyBlockFlags.validatePacked(flags); }
        catch (IllegalArgumentException invalid) { throw new IOException("原生搬迁占位状态无效", invalid); }
    }
}
