package com.nobodiiiii.nexus.runtime;

import java.util.*;
import java.util.regex.Pattern;

import static com.nobodiiiii.nexus.runtime.JournalTables.*;

/** Evaluates the fixed relational expressions used by the world protocol. */
final class JournalQuery {
    private static final Pattern TOKEN = Pattern.compile("'(?:[^']|'')*'|@?\\w+(?:\\.\\w+)?|<=|>=|<>|\\|\\||[(),+*=<>?;-]");
    private static final Set<String> END_SOURCE = Set.of("join", "left", "where", "group", "order", "limit", "on", "using", ")");
    private static final long TRUE = 1L, FALSE = 0L;

    private final List<String> tokens = new ArrayList<>();
    private final Object[] args;
    private int at, parameter;

    private JournalQuery(String sql, Object[] args) {
        var matcher = TOKEN.matcher(sql);
        int end = 0;
        while (matcher.find()) {
            if (!sql.substring(end, matcher.start()).isBlank()) throw new IllegalArgumentException("Invalid world expression: " + sql);
            String token = matcher.group();
            tokens.add(token.startsWith("'") ? token : token.toLowerCase(Locale.ROOT));
            end = matcher.end();
        }
        if (!sql.substring(end).isBlank()) throw new IllegalArgumentException("Invalid world expression: " + sql);
        this.args = args;
    }

    static void define(Database db, String declarations) {
        for (String sql : declarations.split(";")) {
            sql = sql.strip();
            if (!sql.startsWith("CREATE TABLE ")) continue;
            int start = sql.indexOf('('), end = sql.lastIndexOf(')');
            String name = sql.substring(13, start).strip().replace("IF NOT EXISTS ", "").replace("@", "");
            var columns = new ArrayList<String>();
            var keys = new ArrayList<String>();
            var defaults = new ArrayList<>();
            int depth = 0, fieldStart = start + 1;
            boolean quoted = false;
            for (int i = fieldStart; i <= end; i++) {
                char next = sql.charAt(i);
                if (next == '\'') quoted = !quoted;
                if (!quoted && next == '(') depth++;
                if (!quoted && next == ')') depth--;
                if (i != end && (next != ',' || depth != 0 || quoted)) continue;
                String field = sql.substring(fieldStart, i).strip();
                fieldStart = i + 1;
                if (field.startsWith("CHECK")) continue;
                if (field.startsWith("PRIMARY KEY")) {
                    for (String key : field.substring(field.indexOf('(') + 1, field.lastIndexOf(')')).split(",")) keys.add(key.strip());
                    continue;
                }
                String column = field.split("\\s+", 2)[0];
                columns.add(column);
                if (field.contains("PRIMARY KEY")) keys.add(column);
                int defaultAt = field.indexOf("DEFAULT ");
                String initial = defaultAt < 0 ? null : field.substring(defaultAt + 8).strip();
                Object value = null;
                if (initial != null) value = initial.startsWith("'") ? initial.substring(1, initial.lastIndexOf('\'')) : Long.valueOf(initial);
                defaults.add(value);
            }
            db.tables.put(name, new Table(name, columns, keys.stream().map(columns::indexOf).toList(), defaults.toArray()));
        }
    }

    static List<Row> read(Database db, String sql, Object[] args) {
        if (sql.equals("PRAGMA user_version")) return List.of(new Row(new Object[]{(long) db.schema}));
        var parser = new JournalQuery(sql, args);
        var query = parser.select();
        parser.complete(sql);
        return query.run(db, null).stream().map(Row::new).toList();
    }

    static int write(JournalTables db, String sql, Object[] args) {
        var parser = new JournalQuery(sql, args);
        var action = switch (parser.take()) {
            case "insert" -> parser.insert();
            case "update" -> parser.update();
            case "delete" -> parser.delete();
            default -> throw new IllegalArgumentException("Invalid world mutation: " + sql);
        };
        parser.complete(sql);
        return action.run(db);
    }

    private String peek() { return at == tokens.size() ? "" : tokens.get(at); }
    private String take() {
        if (at == tokens.size()) throw new IllegalArgumentException("Incomplete world expression: " + tokens);
        return tokens.get(at++);
    }
    private boolean match(String token) {
        if (!peek().equals(token)) return false;
        at++;
        return true;
    }
    private void require(String token) {
        if (!match(token)) throw new IllegalArgumentException("Expected " + token + " at " + peek() + " in " + tokens);
    }
    private void complete(String sql) {
        match(";");
        if (!peek().isEmpty() || parameter != args.length) throw new IllegalArgumentException("Unexpected world expression suffix: " + sql);
    }

    private record Scope(Database db, Scope parent, String alias, Table table, Object[] row) {
        Object read(String qualifier, String field) {
            if (table != null && (qualifier.isEmpty() || alias.equals(qualifier)) && (table.columns.contains(field) || field.equals("rowid")))
                return row == null ? null : row[table.column(field)];
            if (parent != null) return parent.read(qualifier, field);
            throw new MissingField(qualifier + "." + field);
        }
    }

    private static final class MissingField extends IllegalArgumentException {
        MissingField(String name) { super("Unknown world field " + name); }
    }

    private interface Expr {
        Object eval(Scope scope);
        default void hints(List<Equal> output) {}
        default boolean aggregate() { return false; }
        default Object grouped(List<Scope> group) { return eval(group.get(0)); }
    }

    private record Field(String source, String name) implements Expr {
        @Override public Object eval(Scope scope) { return scope.read(source, name); }
    }
    private record Equal(Expr left, Expr right) implements Expr {
        @Override public Object eval(Scope scope) {
            Object a = left.eval(scope), b = right.eval(scope);
            return a != null && b != null && Objects.equals(indexKey(a), indexKey(b)) ? TRUE : FALSE;
        }
        @Override public void hints(List<Equal> output) { output.add(this); }
    }
    private record Both(Expr left, Expr right) implements Expr {
        @Override public Object eval(Scope scope) { return flag(left.eval(scope)) && flag(right.eval(scope)) ? TRUE : FALSE; }
        @Override public void hints(List<Equal> output) { left.hints(output); right.hints(output); }
    }
    private record Aggregate(String operation, Expr value) implements Expr {
        @Override public Object eval(Scope scope) { throw new IllegalStateException("World aggregate requires a group"); }
        @Override public boolean aggregate() { return true; }
        @Override public Object grouped(List<Scope> group) {
            if (operation.equals("count")) return (long) group.size();
            Object maximum = null;
            for (Scope row : group) {
                Object next = value.eval(row);
                if (next != null && compare(next, maximum) > 0) maximum = next;
            }
            return maximum;
        }
    }

    private static boolean flag(Object value) { return value instanceof Long number && number != 0; }

    private static int compare(Object a, Object b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (a instanceof Long number) return Long.compare(number, (Long)b);
        if (a instanceof byte[] bytes) return Arrays.compareUnsigned(bytes, (byte[])b);
        return ((String)a).compareTo((String)b);
    }

    private record Literal(Object value) implements Expr {
        @Override public Object eval(Scope scope) { return value; }
    }

    private static Expr literal(Object value) { return new Literal(value); }

    private Expr condition() {
        Expr expr = conjunction();
        while (match("or")) {
            Expr left = expr, right = conjunction();
            expr = row -> flag(left.eval(row)) || flag(right.eval(row)) ? TRUE : FALSE;
        }
        return expr;
    }

    private Expr conjunction() {
        Expr expr = predicate();
        while (match("and")) expr = new Both(expr, predicate());
        return expr;
    }

    private Expr predicate() {
        if (match("not")) {
            Expr nested = predicate();
            return row -> flag(nested.eval(row)) ? FALSE : TRUE;
        }
        Expr left = expression();
        if (match("is")) {
            boolean negate = match("not");
            require("null");
            return row -> (left.eval(row) != null) == negate ? TRUE : FALSE;
        }
        if (match("between")) {
            Expr min = expression();
            require("and");
            Expr max = expression();
            return row -> {
                Object value = left.eval(row);
                return value != null && compare(value, min.eval(row)) >= 0 && compare(value, max.eval(row)) <= 0 ? TRUE : FALSE;
            };
        }
        if (match("in")) {
            require("(");
            if (peek().equals("select")) {
                var subquery = select();
                require(")");
                return row -> {
                    Object key = indexKey(left.eval(row));
                    return subquery.run(row.db, row).stream().anyMatch(value -> Objects.equals(key, indexKey(value[0]))) ? TRUE : FALSE;
                };
            }
            List<Expr> accepted = list(this::expression);
            require(")");
            return row -> {
                Object key = indexKey(left.eval(row));
                return accepted.stream().anyMatch(value -> Objects.equals(key, indexKey(value.eval(row)))) ? TRUE : FALSE;
            };
        }
        if (!Set.of("=", "<>", ">", "<", ">=", "<=").contains(peek())) return left;
        String operator = take();
        Expr right = expression();
        if (operator.equals("=")) return new Equal(left, right);
        return row -> {
            Object a = left.eval(row), b = right.eval(row);
            if (a == null || b == null) return FALSE;
            int order = compare(a, b);
            boolean matches = switch (operator) {
                case "<>" -> order != 0;
                case ">" -> order > 0;
                case "<" -> order < 0;
                case ">=" -> order >= 0;
                default -> order <= 0;
            };
            return matches ? TRUE : FALSE;
        };
    }

    private Expr expression() {
        Expr expr = term();
        while (Set.of("+", "-", "||").contains(peek())) {
            String operator = take();
            Expr left = expr, right = term();
            expr = row -> {
                Object a = left.eval(row), b = right.eval(row);
                if (a == null || b == null) return null;
                return switch (operator) {
                    case "+" -> Math.addExact((Long)a, (Long)b);
                    case "-" -> Math.subtractExact((Long)a, (Long)b);
                    default -> a.toString() + b;
                };
            };
        }
        return expr;
    }

    private Expr term() {
        String token = take();
        if (token.equals("(")) {
            if (peek().equals("select")) {
                var query = select();
                require(")");
                return row -> {
                    var rows = query.run(row.db, row);
                    return rows.isEmpty() ? null : rows.get(0)[0];
                };
            }
            Expr expr = condition();
            require(")");
            return expr;
        }
        if (token.equals("exists")) {
            require("(");
            var query = select();
            require(")");
            return row -> query.run(row.db, row).isEmpty() ? FALSE : TRUE;
        }
        if (token.equals("?")) {
            if (parameter >= args.length) throw new IllegalArgumentException("Missing world expression parameter");
            Object value = args[parameter++];
            return literal(value instanceof Number number ? number.longValue() : value);
        }
        if (token.equals("null")) return literal(null);
        if (token.startsWith("'")) return literal(token.substring(1, token.length() - 1).replace("''", "'"));
        if (token.chars().allMatch(Character::isDigit)) return literal(Long.valueOf(token));
        if (match("(")) {
            if (token.equals("coalesce")) {
                var terms = list(this::expression);
                require(")");
                return row -> {
                    for (Expr term : terms) {
                        Object value = term.eval(row);
                        if (value != null) return value;
                    }
                    return null;
                };
            }
            if (!token.equals("count") && !token.equals("max")) throw new IllegalArgumentException("Unknown world function " + token);
            Expr value = match("*") ? literal(TRUE) : expression();
            require(")");
            return new Aggregate(token, value);
        }
        int dot = token.indexOf('.');
        return new Field(dot < 0 ? "" : token.substring(0, dot), token.substring(dot + 1));
    }

    private <T> List<T> list(java.util.function.Supplier<T> parser) {
        var values = new ArrayList<T>();
        do { values.add(parser.get()); } while (match(","));
        return values;
    }

    private record Source(String name, String alias, boolean outer, Expr join) {}
    private record Order(Expr expr, boolean desc) {}
    private record Select(List<Expr> fields, List<Source> sources, Expr where, List<Expr> groups, List<Order> order, Expr limit) {
        List<Object[]> run(Database db, Scope parent) {
            Scope root = parent == null ? new Scope(db, null, "", null, null) : parent;
            var scopes = new ArrayList<Scope>();
            collect(db, root, 0, scopes);
            if (!order.isEmpty()) scopes.sort((a, b) -> {
                for (Order item : order) {
                    int compared = compare(item.expr.eval(a), item.expr.eval(b));
                    if (compared != 0) return item.desc ? -compared : compared;
                }
                return 0;
            });
            int budget = limit == null ? Integer.MAX_VALUE : ((Long)limit.eval(root)).intValue();
            var rows = new ArrayList<Object[]>();
            if (!groups.isEmpty() || fields.stream().anyMatch(Expr::aggregate)) {
                var grouped = new LinkedHashMap<List<Object>, List<Scope>>();
                if (groups.isEmpty()) grouped.put(List.of(), scopes);
                else for (Scope scope : scopes) grouped.computeIfAbsent(groups.stream().map(e -> e.eval(scope)).toList(), ignored -> new ArrayList<>()).add(scope);
                for (var group : grouped.values()) {
                    if (rows.size() == budget) break;
                    rows.add(fields.stream().map(expr -> expr.grouped(group)).toArray());
                }
            } else for (Scope scope : scopes) {
                if (rows.size() == budget) break;
                rows.add(fields.stream().map(expr -> expr.eval(scope)).toArray());
            }
            return rows;
        }

        private void collect(Database db, Scope parent, int depth, List<Scope> output) {
            if (depth == sources.size()) {
                if (flag(where.eval(parent))) output.add(parent);
                return;
            }
            Source source = sources.get(depth);
            Table table = db.table(source.name);
            Collection<Object[]> candidates = table.rows.values();
            var hints = new ArrayList<Equal>();
            source.join.hints(hints);
            if (!source.outer) where.hints(hints);
            for (Equal hint : hints) {
                candidates = narrow(candidates, source, table, parent, hint.left, hint.right);
                candidates = narrow(candidates, source, table, parent, hint.right, hint.left);
            }
            boolean matched = false;
            for (Object[] row : candidates) {
                Scope linked = new Scope(db, parent, source.alias, table, row);
                if (!flag(source.join.eval(linked))) continue;
                matched = true;
                collect(db, linked, depth + 1, output);
            }
            if (!matched && source.outer) collect(db, new Scope(db, parent, source.alias, table, null), depth + 1, output);
        }

        private static Collection<Object[]> narrow(Collection<Object[]> current, Source source, Table table,
                                                    Scope parent, Expr candidate, Expr value) {
            if (!(candidate instanceof Field field) || !table.columns.contains(field.name)
                || !field.source.isEmpty() && !field.source.equals(source.alias)) return current;
            if (value instanceof Field other && (other.source.equals(source.alias) || other.source.isEmpty())) return current;
            if (!(value instanceof Field) && !(value instanceof Literal)) return current;
            try {
                Collection<Object[]> indexed = table.matching(field.name, value.eval(parent));
                return indexed.size() < current.size() ? indexed : current;
            } catch (MissingField unavailable) {
                return current;
            }
        }
    }

    private Select select() {
        require("select");
        List<Expr> fields = list(this::condition);
        require("from");
        var sources = new ArrayList<Source>();
        sources.add(source(false, ""));
        while (peek().equals("join") || peek().equals("left")) {
            boolean outer = match("left");
            require("join");
            sources.add(source(outer, sources.get(sources.size() - 1).alias));
        }
        Expr where = match("where") ? condition() : literal(TRUE);
        List<Expr> groups = List.of();
        if (match("group")) { require("by"); groups = list(this::expression); }
        List<Order> order = List.of();
        if (match("order")) {
            require("by");
            order = list(() -> {
                Expr expr = expression();
                boolean desc = match("desc");
                if (!desc) match("asc");
                return new Order(expr, desc);
            });
        }
        return new Select(fields, sources, where, groups, order, match("limit") ? expression() : null);
    }

    private Source source(boolean outer, String previous) {
        String name = tableName();
        String alias = !peek().isEmpty() && !END_SOURCE.contains(peek()) ? take() : name;
        Expr join = literal(TRUE);
        if (match("on")) join = condition();
        else if (match("using")) {
            require("(");
            for (String field : list(this::take)) join = new Both(join, new Equal(new Field(previous, field), new Field(alias, field)));
            require(")");
        }
        return new Source(name, alias, outer, join);
    }

    private String tableName() { return take().replace("@", ""); }

    private interface Mutation { int run(JournalTables db); }
    private record Assignment(String field, Expr value) {}

    private List<Assignment> assignments() {
        return list(() -> {
            String field = take();
            require("=");
            return new Assignment(field, expression());
        });
    }

    private Mutation insert() {
        String mode = match("or") ? take() : "";
        require("into");
        String name = tableName();
        List<String> fields = match("(") ? list(this::take) : null;
        if (fields != null) require(")");
        List<Expr> values;
        Select select;
        if (match("values")) {
            require("(");
            values = list(this::expression);
            require(")");
            select = null;
        } else {
            values = List.of();
            select = select();
        }
        List<Assignment> conflict;
        if (match("on")) {
            require("conflict"); require("("); list(this::take); require(")"); require("do"); require("update"); require("set");
            conflict = assignments();
        } else conflict = List.of();
        return db -> {
            Table table = db.database.table(name);
            Scope root = new Scope(db.database, null, "", null, null);
            List<Object[]> rows = select == null ? Collections.singletonList(values.stream().map(value -> value.eval(root)).toArray())
                : select.run(db.database, root);
            int affected = 0;
            for (Object[] valuesToInsert : rows) {
                var columns = fields == null ? table.columns : fields;
                if (columns.size() != valuesToInsert.length) throw new IllegalArgumentException("World row does not match " + name);
                Object[] next = Arrays.copyOf(table.defaults, table.columns.size() + 1);
                next[table.columns.size()] = ++table.nextId;
                for (int i = 0; i < columns.size(); i++) next[table.column(columns.get(i))] = valuesToInsert[i];
                Object[] old = table.rows.get(table.key(next));
                if (old != null && mode.equals("ignore")) continue;
                if (old != null && !conflict.isEmpty()) {
                    var excluded = new Scope(db.database, root, "excluded", table, next);
                    next = assigned(table, old, conflict, new Scope(db.database, excluded, name, table, old));
                } else if (old != null && !mode.equals("replace")) throw new IllegalStateException("Duplicate world row in " + name);
                db.replace(table, old, next);
                affected++;
            }
            return affected;
        };
    }

    private Mutation update() {
        String name = tableName();
        require("set");
        var values = assignments();
        return changed(name, values, match("where") ? condition() : literal(TRUE));
    }

    private Mutation delete() {
        require("from");
        String name = tableName();
        return changed(name, null, match("where") ? condition() : literal(TRUE));
    }

    private static Mutation changed(String name, List<Assignment> values, Expr where) {
        return db -> {
            Table table = db.database.table(name);
            var selection = new Select(List.of(new Field(name, "rowid")), List.of(new Source(name, name, false, literal(TRUE))),
                where, List.of(), List.of(), null);
            var selected = new ArrayList<Scope>();
            selection.collect(db.database, new Scope(db.database, null, "", null, null), 0, selected);
            for (Scope row : selected) db.replace(table, row.row, values == null ? null : assigned(table, row.row, values, row));
            return selected.size();
        };
    }

    private static Object[] assigned(Table table, Object[] old, List<Assignment> values, Scope row) {
        Object[] next = old.clone();
        for (Assignment item : values) next[table.column(item.field)] = item.value.eval(row);
        return next;
    }
}
