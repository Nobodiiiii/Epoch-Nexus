package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;
import java.util.zip.CRC32C;

import static java.nio.file.StandardOpenOption.*;

/** One shared in-memory authority per world. Only a native save or final close publishes its changes. */
final class JournalTables implements AutoCloseable {
    static final int MAGIC = 0x4e584a31, MAX_RECORD = 128 * 1024 * 1024;
    private static final Map<Path, Database> OPEN = new HashMap<>();
    final Database database;
    private final WorldWriteLanes lanes;
    private final List<Change> changes = new ArrayList<>();
    private boolean inTransaction, writing;
    private long bulkStarted;
    private CommitTiming timing;
    private boolean closed;

    record CommitTiming(long queuedAt, long acquiredAt, long validatedAt, long committedAt) {}
    enum FaultPoint { BEFORE_COMMIT, AFTER_COMMIT, HALF_APPEND }
    @FunctionalInterface interface Fault { void hit(FaultPoint point) throws IOException; }

    JournalTables(Path file) { this(file, null); }

    JournalTables(Path file, WorldWriteLanes lanes) {
        this.lanes = lanes;
        synchronized (OPEN) {
            var key = file.toAbsolutePath().normalize();
            if (!OPEN.containsKey(key)) {
                // A launcher may pass the same world via its Windows short path before its first commit.
                try { key = key.getParent().toRealPath().resolve(key.getFileName()); }
                catch (NoSuchFileException missing) { /* A new journal may create its parent later. */ }
                catch (IOException failed) { throw new UncheckedIOException(failed); }
            }
            database = OPEN.computeIfAbsent(key, Database::new);
            database.references++;
        }
    }

    record Row(Object[] values) {
        String string(int index) { return (String) values[index]; }
        long number(int index) { return (Long) values[index]; }
        int integer(int index) { return Math.toIntExact(number(index)); }
        byte[] bytes(int index) { return (byte[]) values[index]; }
    }

    private record Bytes(byte[] value) {
        @Override public boolean equals(Object other) {
            return other instanceof Bytes bytes && Arrays.equals(value, bytes.value);
        }
        @Override public int hashCode() { return Arrays.hashCode(value); }
    }

    static Object indexKey(Object value) { return value instanceof byte[] bytes ? new Bytes(bytes) : value; }

    static final class Table {
        final String name;
        final List<String> columns;
        final List<Integer> primary;
        final Object[] defaults;
        final Map<List<Object>, Object[]> rows = new LinkedHashMap<>();
        final List<Map<Object, Set<Object[]>>> indexes = new ArrayList<>();
        long nextId;

        Table(String name, List<String> columns, List<Integer> primary, Object[] defaults) {
            this.name = name;
            this.columns = List.copyOf(columns);
            this.primary = List.copyOf(primary);
            this.defaults = defaults;
            for (int i = 0; i < columns.size(); i++) indexes.add(new HashMap<>());
        }

        int column(String name) {
            int column = name.equals("rowid") ? columns.size() : columns.indexOf(name);
            if (column < 0) throw new IllegalArgumentException("Unknown column " + this.name + "." + name);
            return column;
        }

        List<Object> key(Object[] row) {
            var key = new ArrayList<Object>();
            for (int index : primary) key.add(indexKey(row[index]));
            if (key.isEmpty()) key.add(row[columns.size()]);
            return key;
        }

        void add(Object[] row) {
            rows.put(key(row), row);
            nextId = Math.max(nextId, (Long) row[columns.size()]);
            for (int i = 0; i < columns.size(); i++) {
                if (row[i] instanceof byte[] && !columns.get(i).equals("id")) continue;
                indexes.get(i).computeIfAbsent(indexKey(row[i]), ignored -> new LinkedHashSet<>()).add(row);
            }
        }

        void remove(Object[] row) {
            rows.remove(key(row));
            for (int i = 0; i < columns.size(); i++) {
                Object key = indexKey(row[i]);
                var index = indexes.get(i);
                var matching = index.get(key);
                if (matching != null && matching.remove(row) && matching.isEmpty()) index.remove(key);
            }
        }

        Collection<Object[]> matching(String field, Object value) {
            int index = column(field);
            if (index == columns.size() || value instanceof byte[] && !field.equals("id")) return rows.values();
            return indexes.get(index).getOrDefault(indexKey(value), Set.of());
        }
    }

    private record Change(String table, boolean add, Object[] row) {
        long upperBound() {
            long bytes = 7L + 3L * table.length();
            for (Object value : row)
                bytes += value instanceof byte[] data ? 5L + data.length :
                    value instanceof String text ? 5L + 3L * text.length() : 9;
            return bytes;
        }

        void write(DataOutputStream out) throws IOException {
            out.writeUTF(table);
            out.writeBoolean(add);
            out.writeInt(row.length);
            for (Object value : row) {
                if (value == null) out.writeByte(0);
                else if (value instanceof Long number) { out.writeByte(1); out.writeLong(number); }
                else if (value instanceof String string) { out.writeByte(2); writeBytes(out, string.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
                else { out.writeByte(3); writeBytes(out, (byte[])value); }
            }
        }

        static Change read(DataInputStream in) throws IOException {
            String table = in.readUTF();
            boolean add = in.readBoolean();
            int count = in.readInt();
            if (count < 1 || count > 32) throw new IOException("Invalid journal row");
            Object[] row = new Object[count];
            for (int i = 0; i < count; i++) row[i] = switch (in.readByte()) {
                case 0 -> null;
                case 1 -> in.readLong();
                case 2 -> new String(readBytes(in), java.nio.charset.StandardCharsets.UTF_8);
                case 3 -> readBytes(in);
                default -> throw new IOException("Invalid journal value");
            };
            return new Change(table, add, row);
        }

        private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        private static byte[] readBytes(DataInputStream in) throws IOException {
            int count = in.readInt();
            if (count < 0 || count > in.available()) throw new IOException("Invalid journal value length");
            return in.readNBytes(count);
        }
    }

    static final class Database {
        final Path file;
        final Map<String, Table> tables = new HashMap<>();
        volatile boolean loaded;
        int references;
        volatile int schema = 3;
        // JournalQuery replaces a row by identity. A removal cancels a pending addition
        // of that same row, so repeated updates retain only the original and final rows.
        final Map<Object[], Change> pending = new LinkedHashMap<>();
        long commits, savedEnd, observedLength;
        int savedSchema = 3;
        Fault fault;

        Database(Path file) { this.file = file; }

        Table table(String name) {
            Table table = tables.get(name);
            if (table == null) throw new IllegalArgumentException("Unknown world table " + name);
            return table;
        }

        void load() {
            if (loaded) return;
            schema = 3;
            for (Table table : tables.values()) {
                table.rows.clear();
                table.indexes.forEach(Map::clear);
                table.nextId = 0;
            }
            try {
                if (Files.exists(file)) try (var channel = FileChannel.open(file, READ)) {
                    observedLength = channel.size();
                    var header = ByteBuffer.allocate(12);
                    while (channel.position() < channel.size()) {
                        header.clear();
                        if (!read(channel, header)) break;
                        header.flip();
                        int magic = header.getInt(), size = header.getInt(), checksum = header.getInt();
                        if (magic != MAGIC || size < 8 || size > MAX_RECORD) throw new IOException("Invalid world journal header");
                        if (channel.size() - channel.position() < size) break;
                        var body = ByteBuffer.allocate(size);
                        if (!read(channel, body) || checksum != checksum(body.array())) throw new IOException("World journal checksum differs");
                        try (var input = new DataInputStream(new ByteArrayInputStream(body.array()))) {
                            schema = input.readInt();
                            int n = input.readInt();
                            if (n < 0 || n > size / 7) throw new IOException("Invalid world journal operation count");
                            for (int i = 0; i < n; i++) apply(Change.read(input));
                            if (input.available() != 0) throw new IOException("Unexpected world journal data");
                        }
                        savedEnd = channel.position();
                    }
                }
                savedSchema = schema;
                loaded = true;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private static boolean read(FileChannel channel, ByteBuffer target) throws IOException {
            while (target.hasRemaining()) if (channel.read(target) < 0) return false;
            return true;
        }

        void apply(Change change) throws IOException {
            Table table = table(change.table);
            if (change.row.length != table.columns.size() + 1 || !(change.row[table.columns.size()] instanceof Long))
                throw new IOException("Invalid world journal table shape");
            Object[] prior = table.rows.get(table.key(change.row));
            if (prior != null) table.remove(prior);
            if (change.add) table.add(change.row);
        }

        void checkFault(FaultPoint point) {
            if (fault != null) try { fault.hit(point); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        CommitTiming commit(List<Change> changes, long queuedAt, long acquiredAt) {
            if (changes.isEmpty()) return null;
            long validatedAt = System.nanoTime();
            checkFault(FaultPoint.BEFORE_COMMIT);
            for (var change : changes) {
                if (!change.add && pending.remove(change.row) != null) continue;
                pending.put(change.row, change);
            }
            commits++;
            return new CommitTiming(queuedAt, acquiredAt, validatedAt, System.nanoTime());
        }

        /** Called under the database monitor, never while waiting for a remote server.
         * Keep the previous prefix and every pending row on I/O failure, for the next save. */
        synchronized void checkpoint() {
            if (!loaded || pending.isEmpty() && schema == savedSchema && observedLength == savedEnd) return;
            try {
                long end;
                try (var channel = FileChannel.open(file, CREATE, WRITE)) {
                    if (channel.size() != observedLength || channel.size() < savedEnd)
                        throw new IOException("World journal changed outside the mounted authority");
                    channel.truncate(savedEnd).position(savedEnd);
                    try {
                        var batch = new ArrayList<Change>();
                        long size = 8;
                        for (var change : pending.values()) {
                            long bytes = change.upperBound();
                            if (!batch.isEmpty() && size + bytes > (8L << 20)) {
                                writeRecord(channel, batch);
                                batch.clear();
                                size = 8;
                            }
                            batch.add(change);
                            size += bytes;
                        }
                        if (!batch.isEmpty() || schema != savedSchema) writeRecord(channel, batch);
                        end = channel.position();
                    } catch (IOException failure) {
                        try { channel.truncate(savedEnd); }
                        catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                        throw failure;
                    } finally { observedLength = channel.size(); }
                }
                savedEnd = end;
                savedSchema = schema;
                pending.clear();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private void writeRecord(FileChannel channel, List<Change> batch) throws IOException {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeInt(schema);
                out.writeInt(batch.size());
                for (Change change : batch) change.write(out);
            }
            if (bytes.size() > MAX_RECORD) throw new IOException("World row exceeds journal budget");
            byte[] body = bytes.toByteArray();
            var header = ByteBuffer.allocate(12).putInt(MAGIC).putInt(body.length).putInt(checksum(body)).flip();
            while (header.hasRemaining()) channel.write(header);
            var data = ByteBuffer.wrap(body);
            if (fault != null) {
                data.limit(body.length / 2);
                while (data.hasRemaining()) channel.write(data);
                fault.hit(FaultPoint.HALF_APPEND);
                data.limit(body.length);
            }
            while (data.hasRemaining()) channel.write(data);
        }

        private static int checksum(byte[] data) {
            var crc = new CRC32C();
            crc.update(data);
            return (int) crc.getValue();
        }
    }

    void schema(String... declarations) {
        if (database.loaded) return;
        synchronized (database) {
            if (database.loaded) return;
            if (database.tables.isEmpty()) for (String declaration : declarations) JournalQuery.define(database, declaration);
            database.load();
        }
    }

    Row row(String query, Object... args) {
        var rows = rows(query, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Row> rows(String query, Object... args) {
        synchronized (database) {
            database.load();
            return JournalQuery.read(database, query, args);
        }
    }

    int update(String query, Object... args) {
        if (!inTransaction) return transaction(true, () -> update(query, args));
        if (!writing) throw new IllegalStateException("Read-only world transaction");
        return JournalQuery.write(this, query, args);
    }

    void replace(Table table, Object[] old, Object[] next) {
        if (old != null) {
            table.remove(old);
            changes.add(new Change(table.name, false, old));
        }
        if (next != null) {
            table.add(next);
            changes.add(new Change(table.name, true, next));
        }
    }

    <T> T transaction(boolean write, Supplier<T> body) { return transaction(write, false, body); }

    <T> T transaction(boolean write, boolean bulk, Supplier<T> body) {
        long queuedAt = System.nanoTime();
        Supplier<T> action = () -> {
            synchronized (database) {
                if (inTransaction) throw new IllegalStateException("Nested world transaction");
                long acquiredAt = System.nanoTime();
                database.load();
                inTransaction = true;
                writing = write;
                timing = null;
                bulkStarted = bulk ? System.nanoTime() : 0;
                int schema = database.schema;
                T result;
                try {
                    result = body.get();
                    timing = database.commit(changes, queuedAt, acquiredAt);
                } catch (RuntimeException | Error failed) {
                    database.schema = schema;
                    for (int i = changes.size() - 1; i >= 0; i--) {
                        var change = changes.get(i);
                        Table table = database.table(change.table);
                        if (change.add) table.remove(change.row);
                        else table.add(change.row);
                    }
                    throw failed;
                } finally {
                    changes.clear();
                    inTransaction = writing = false;
                    bulkStarted = 0;
                }
                // A lost acknowledgement must not roll back a committed decision.
                if (timing != null) database.checkFault(FaultPoint.AFTER_COMMIT);
                return result;
            }
        };
        // Scoped terrain reads must also queue or they can pass a player transaction waiting for the same monitor.
        return lanes != null && (write || database.schema == ZoneProtocol.SCHEMA) ? lanes.write(bulk, action) : action.get();
    }

    WorldWriteLanes.Metrics writeMetrics() { return lanes == null ? null : lanes.metrics(); }
    CommitTiming commitTiming() { return timing; }
    void checkpoint() { database.checkpoint(); }

    boolean bulkBudgetUsed() {
        return bulkStarted != 0 && System.nanoTime() - bulkStarted >= WorldWriteLanes.BULK_TARGET_NANOS;
    }

    @Override public void close() {
        synchronized (OPEN) {
            if (closed) return;
            closed = true;
            if (--database.references == 0) {
                // If close fails, a reopen in this process retains the unsaved decision.
                database.checkpoint();
                OPEN.remove(database.file, database);
            }
        }
    }
}
