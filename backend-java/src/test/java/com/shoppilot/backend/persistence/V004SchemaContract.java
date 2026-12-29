package com.shoppilot.backend.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 用冻结的迁移文件建立期望结构；此处只读取文件和数据库元数据。 */
final class V004SchemaContract {
    private static final Pattern TABLE = Pattern.compile(
            "(?ms)^CREATE TABLE (\\w+) \\(\\R(.*?)^\\) ENGINE=(\\w+) DEFAULT CHARSET=(\\w+) COLLATE=(\\w+);");
    private static final Pattern COLUMN = Pattern.compile(
            "(?is)^(\\w+) ([a-z]+(?:\\(\\d+(?:,\\d+)?\\))?(?: UNSIGNED)?) (.+)$");
    private static final Pattern ATTRIBUTES = Pattern.compile(
            "(?i)(?:CHARACTER SET (\\w+) COLLATE (\\w+) )?(NOT NULL|NULL)"
                    + "(?: DEFAULT ('[^']*'|[\\w.]+(?:\\(\\d+\\))?))?"
                    + "(?: (AUTO_INCREMENT|ON UPDATE CURRENT_TIMESTAMP\\(\\d+\\)))?");
    private static final Pattern GENERATED = Pattern.compile("(?is)GENERATED ALWAYS AS \\((.*)\\) STORED");
    private static final Pattern KEY = Pattern.compile("(?s)(PRIMARY KEY|UNIQUE KEY \\w+|KEY \\w+) \\(([^()]+)\\)");
    private static final Pattern FK = Pattern.compile(
            "(?is)CONSTRAINT (\\w+) FOREIGN KEY \\(([^()]+)\\)\\s+REFERENCES (\\w+) \\(([^()]+)\\)"
                    + "(?: ON DELETE (RESTRICT|NO ACTION|CASCADE|SET NULL))?"
                    + "(?: ON UPDATE (RESTRICT|NO ACTION|CASCADE|SET NULL))?");
    private static final Pattern CHECK = Pattern.compile("(?s)CONSTRAINT (\\w+) CHECK \\((.*)\\)");
    private static final Pattern TRIGGER = Pattern.compile(
            "(?ms)^CREATE TRIGGER (\\w+) (BEFORE|AFTER) (UPDATE|INSERT|DELETE) ON (\\w+)\\s+FOR EACH ROW (.*?);");
    private static final String EXECUTION = "agent_execution";
    private static final String STATUS_CHECK = "ck_execution_status";

    record Column(String name, String type, boolean nullable, String defaultValue,
                  String charset, String collation, String extra, Object generated) { }
    record Index(boolean unique, List<String> columns) { }
    record ForeignKey(String table, List<String> local, List<String> referenced, String onDelete, String onUpdate) { }
    record Trigger(String table, String timing, String event, List<String> body) { }
    record Table(String engine, String charset, String collation, List<Column> columns,
                 Map<String, Index> indexes, Map<String, ForeignKey> foreignKeys, Map<String, Object> checks) { }

    enum Version { V002, V003, V004 }

    private final Map<String, Table> core;
    private final Map<String, Table> receipts;
    private final Map<String, Table> additions;
    private final Map<String, Trigger> triggers;
    private final Object executionStatus;
    private final List<String> allowedStatuses;

    static V004SchemaContract load() {
        var directory = Path.of("database", "migrations");
        if (!Files.isDirectory(directory)) {
            directory = Path.of("..", "database", "migrations");
        }
        return new V004SchemaContract(
                read(directory, "V001"), read(directory, "V002"), read(directory, "V003"), read(directory, "V004"));
    }

    private V004SchemaContract(String v1, String v2, String v3, String v4) {
        var original = tables(v1);
        var execution = original.get(EXECUTION);
        var amendment = Pattern.compile("(?m)^\\s+ADD COLUMN (.+),$").matcher(v2);
        assertThat(amendment.find()).as("V002 execution_source 定义").isTrue();
        var columns = new ArrayList<>(execution.columns());
        columns.add(column(amendment.group(1), execution.charset(), execution.collation()));
        original.put(EXECUTION, new Table(execution.engine(), execution.charset(), execution.collation(), columns,
                execution.indexes(), execution.foreignKeys(), execution.checks()));

        core = Map.copyOf(original);
        receipts = Map.copyOf(tables(v3));
        additions = Map.copyOf(tables(v4));

        var status = Pattern.compile("(?s)ADD CONSTRAINT " + STATUS_CHECK + " CHECK \\((.*?)\\)\\s*;")
                .matcher(v4);
        assertThat(status.find()).as("V004 状态 CHECK 定义").isTrue();
        executionStatus = SchemaExpression.canonical(status.group(1));
        var statusTokens = SchemaExpression.tokens(status.group(1));
        assertThat(statusTokens.subList(0, 3)).containsExactly("status", "in", "(");
        allowedStatuses = statusTokens.stream().filter(value -> value.startsWith("'"))
                .map(value -> value.substring(1, value.length() - 1)).toList();

        var triggerDefinitions = new LinkedHashMap<String, Trigger>();
        var trigger = TRIGGER.matcher(v4);
        while (trigger.find()) {
            triggerDefinitions.put(trigger.group(1), new Trigger(
                    trigger.group(4), trigger.group(2), trigger.group(3), triggerBody(trigger.group(5))));
        }
        triggers = Map.copyOf(triggerDefinitions);
    }

    Set<String> coreNames() {
        return core.keySet();
    }

    Map<String, Table> additions() {
        return additions;
    }

    Map<String, Trigger> triggers() {
        return triggers;
    }

    List<String> allowedStatuses() {
        return allowedStatuses;
    }

    Set<String> names(Version version) {
        var names = new java.util.HashSet<>(core.keySet());
        if (version != Version.V002) {
            names.addAll(receipts.keySet());
        }
        if (version == Version.V004) {
            names.addAll(additions.keySet());
        }
        return names;
    }

    Version version(List<String> tables) {
        for (var version : Version.values()) {
            if (tables.size() == names(version).size() && names(version).equals(Set.copyOf(tables))) {
                return version;
            }
        }
        throw new AssertionError("专用库表清单不符合 V002、V003 或 V004，可能有部分迁移：" + tables);
    }

    Version verifyHistorical(JdbcTemplate jdbc) {
        var version = version(jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'
                """, String.class));

        core.forEach((name, table) -> verifyTable(jdbc, name, table, version));
        return version;
    }

    void requireRcVersion(Version actual) {
        assertThat(actual).as("先单独批准并完整应用 V004").isEqualTo(Version.V004);
    }

    // 先由独立审计连接核验全库，再由业务连接核验本链路的表。
    void verifyBusiness(JdbcTemplate runtime, String... tables) {
        new IntegrationEndpoint(IntegrationEndpoint.Scope.RC, System.getenv()).auditSchema(this);
        for (String name : tables) {
            verifyTable(runtime, name, definition(name), Version.V004);
        }
    }

    // 不要求业务或审计身份拥有触发器管理权限。
    void verifyRcTables(JdbcTemplate jdbc) {
        requireRcVersion(verifyHistorical(jdbc));
        assertThat(jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
                """, String.class)).containsExactlyInAnyOrderElementsOf(names(Version.V004));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
                """, Integer.class)).isEqualTo(214);
        receipts.forEach((name, table) -> verifyTable(jdbc, name, table, Version.V004));
        additions.forEach((name, table) -> verifyTable(jdbc, name, table, Version.V004));
    }

    void verifyV004(JdbcTemplate jdbc) {
        verifyRcTables(jdbc);
        var actual = new LinkedHashMap<String, Trigger>();
        jdbc.query("""
                SELECT TRIGGER_NAME, EVENT_OBJECT_TABLE, ACTION_TIMING, EVENT_MANIPULATION,
                       ACTION_STATEMENT, ACTION_ORIENTATION
                FROM information_schema.TRIGGERS
                WHERE TRIGGER_SCHEMA=DATABASE()
                """, (RowCallbackHandler) row -> {
            if (additions.containsKey(row.getString(2)) || triggers.containsKey(row.getString(1))) {
                assertThat(row.getString(6)).isEqualTo("ROW");
                actual.put(row.getString(1), new Trigger(row.getString(2), row.getString(3),
                        row.getString(4), triggerBody(row.getString(5))));
            }
        });
        assertThat(actual).as("V004 触发器定义及可见性").isEqualTo(triggers);
    }

    Table definition(String name) {
        if (core.containsKey(name)) return core.get(name);
        if (receipts.containsKey(name)) return receipts.get(name);
        return additions.get(name);
    }

    void verifyColumns(String name, List<Column> columns) {
        assertThat(columns).as("%s 字段定义与顺序", name).containsExactlyElementsOf(definition(name).columns());
    }

    private void verifyTable(JdbcTemplate jdbc, String name, Table expected, Version version) {
        var storage = jdbc.queryForObject("""
                SELECT CONCAT(LOWER(ENGINE), ':', TABLE_COLLATION) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND TABLE_TYPE='BASE TABLE'
                """, String.class, name);
        assertThat(storage).as("%s 存储引擎和排序规则", name)
                .isEqualTo(expected.engine().toLowerCase(Locale.ROOT) + ":" + expected.collation());

        var columns = jdbc.query("""
                SELECT COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,CHARACTER_SET_NAME,COLLATION_NAME,
                       EXTRA,GENERATION_EXPRESSION
                FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION
                """, (row, index) -> new Column(row.getString(1), row.getString(2),
                row.getString(3).equals("YES"), defaultValue(row.getString(4)), row.getString(5), row.getString(6),
                row.getString(7).toLowerCase(Locale.ROOT).replace("default_generated", "").strip(),
                expressionOrNull(row.getString(8))), name);
        verifyColumns(name, columns);

        var indexes = new LinkedHashMap<String, Index>();
        jdbc.query("""
                SELECT INDEX_NAME,NON_UNIQUE,COLUMN_NAME,COLLATION,SUB_PART,INDEX_TYPE,IS_VISIBLE,EXPRESSION
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY INDEX_NAME,SEQ_IN_INDEX
                """, (RowCallbackHandler) row -> {
            assertThat(row.getString(6)).isEqualTo("BTREE");
            assertThat(row.getString(7)).isEqualTo("YES");
            assertThat(row.getObject(5)).isNull();
            assertThat(row.getString(8)).isNull();
            assertThat(row.getString(4)).isIn("A", "D");
            boolean unique = row.getInt(2) == 0;
            var index = indexes.computeIfAbsent(row.getString(1),
                    ignored -> new Index(unique, new ArrayList<>()));
            index.columns().add(row.getString(3) + ("D".equals(row.getString(4)) ? " desc" : ""));
        }, name);

        expected.indexes().forEach((key, index) ->
                assertThat(indexes.get(key)).as("%s.%s 索引", name, key).isEqualTo(index));
        indexes.forEach((key, index) -> {
            if (!expected.indexes().containsKey(key)) {
                assertThat(index.unique()).as("%s.%s 非声明唯一索引", name, key).isFalse();
                assertThat(expected.foreignKeys().values()).as("%s.%s InnoDB 外键辅助索引", name, key)
                        .anyMatch(foreignKey -> foreignKey.local().equals(index.columns()));
            }
        });

        var foreignKeys = new LinkedHashMap<String, ForeignKey>();
        jdbc.query("""
                SELECT k.CONSTRAINT_NAME, k.COLUMN_NAME,k.REFERENCED_TABLE_NAME,k.REFERENCED_COLUMN_NAME,
                       r.DELETE_RULE,r.UPDATE_RULE,k.REFERENCED_TABLE_SCHEMA=DATABASE()
                FROM information_schema.KEY_COLUMN_USAGE k
                JOIN information_schema.REFERENTIAL_CONSTRAINTS r
                  ON r.CONSTRAINT_SCHEMA=k.CONSTRAINT_SCHEMA AND r.TABLE_NAME=k.TABLE_NAME
                 AND r.CONSTRAINT_NAME=k.CONSTRAINT_NAME
                WHERE k.TABLE_SCHEMA=DATABASE() AND k.TABLE_NAME=?
                ORDER BY k.CONSTRAINT_NAME,k.ORDINAL_POSITION
                """, (RowCallbackHandler) row -> {
            assertThat(row.getBoolean(7)).as("外键目标必须在当前库").isTrue();
            String key = row.getString(1);
            String referencedTable = row.getString(3);
            String delete = action(row.getString(5));
            String update = action(row.getString(6));
            var fk = foreignKeys.computeIfAbsent(key,
                    ignored -> new ForeignKey(referencedTable, new ArrayList<>(), new ArrayList<>(), delete, update));
            fk.local().add(row.getString(2));
            fk.referenced().add(row.getString(4));
        }, name);
        assertThat(foreignKeys).as("%s 外键及引用规则", name).isEqualTo(expected.foreignKeys());

        var checks = new LinkedHashMap<String, Object>();
        jdbc.query("""
                SELECT t.CONSTRAINT_NAME,t.ENFORCED,c.CHECK_CLAUSE
                FROM information_schema.TABLE_CONSTRAINTS t
                JOIN information_schema.CHECK_CONSTRAINTS c
                  ON c.CONSTRAINT_SCHEMA=t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME=t.CONSTRAINT_NAME
                WHERE t.TABLE_SCHEMA=DATABASE() AND t.TABLE_NAME=? AND t.CONSTRAINT_TYPE='CHECK'
                """, (RowCallbackHandler) row -> {
            assertThat(row.getString(2)).as("%s.%s 必须启用", name, row.getString(1)).isEqualTo("YES");
            checks.put(row.getString(1), SchemaExpression.canonical(row.getString(3)));
        }, name);
        var expectedChecks = new LinkedHashMap<>(expected.checks());
        if (name.equals(EXECUTION) && version == Version.V004) {
            expectedChecks.put(STATUS_CHECK, executionStatus);
        }
        assertThat(checks).as("%s CHECK 表达式", name).isEqualTo(expectedChecks);
    }

    private static Map<String, Table> tables(String ddl) {
        var tables = new LinkedHashMap<String, Table>();
        var table = TABLE.matcher(ddl);
        while (table.find()) {
            var columns = new ArrayList<Column>();
            var indexes = new LinkedHashMap<String, Index>();
            var keys = new LinkedHashMap<String, ForeignKey>();
            var checks = new LinkedHashMap<String, Object>();
            for (String part : tableBody(table.group(2))) {
                var index = KEY.matcher(part);
                var fk = FK.matcher(part);
                var check = CHECK.matcher(part);
                if (index.matches()) {
                    String head = index.group(1);
                    boolean primary = head.equals("PRIMARY KEY");
                    String name = primary ? "PRIMARY" : head.substring(head.lastIndexOf(' ') + 1);
                    indexes.put(name, new Index(primary || head.startsWith("UNIQUE"), names(index.group(2))));
                } else if (fk.matches()) {
                    keys.put(fk.group(1), new ForeignKey(fk.group(3), names(fk.group(2)), names(fk.group(4)),
                            action(fk.group(5)), action(fk.group(6))));
                } else if (check.matches()) {
                    checks.put(check.group(1), SchemaExpression.canonical(check.group(2)));
                } else {
                    columns.add(column(part, table.group(4), table.group(5)));
                }
            }
            tables.put(table.group(1), new Table(table.group(3), table.group(4), table.group(5),
                    columns, indexes, keys, checks));
        }
        return tables;
    }

    private static List<String> tableBody(String body) {
        var fields = new ArrayList<String>();
        int depth = 0;
        int begin = 0;
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'') {
                quoted = !quoted;
            } else if (!quoted) {
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                } else if (c == ',' && depth == 0) {
                    fields.add(body.substring(begin, i).strip());
                    begin = i + 1;
                }
            }
        }
        assertThat(depth).isZero();
        assertThat(quoted).isFalse();
        fields.add(body.substring(begin).strip());
        return fields;
    }

    private static Column column(String definition, String tableCharset, String tableCollation) {
        var column = COLUMN.matcher(definition);
        assertThat(column.matches()).as("DDL 字段 %s", definition).isTrue();
        String name = column.group(1);
        String type = column.group(2).toLowerCase(Locale.ROOT);
        String tail = column.group(3);
        var expression = GENERATED.matcher(tail);
        if (expression.matches()) {
            return new Column(name, type, true, null, null, null, "stored generated",
                    SchemaExpression.canonical(expression.group(1)));
        }

        var attrs = ATTRIBUTES.matcher(tail);
        assertThat(attrs.matches()).as("%s 字段属性 %s", name, tail).isTrue();
        boolean text = type.startsWith("char") || type.startsWith("varchar") || type.endsWith("text");
        String charset = attrs.group(1) == null && text ? tableCharset : attrs.group(1);
        String collation = attrs.group(2) == null && text ? tableCollation : attrs.group(2);
        String value = attrs.group(4);
        if (value != null && value.startsWith("'")) {
            value = value.substring(1, value.length() - 1);
        }
        return new Column(name, type, attrs.group(3).equals("NULL"), defaultValue(value), charset, collation,
                attrs.group(5) == null ? "" : attrs.group(5).toLowerCase(Locale.ROOT), null);
    }

    private static String defaultValue(String value) {
        if (value != null && value.toUpperCase(Locale.ROOT).startsWith("CURRENT_TIMESTAMP(")) {
            return value.toUpperCase(Locale.ROOT);
        }
        return "NULL".equals(value) ? null : value;
    }

    private static Object expressionOrNull(String expression) {
        return expression == null || expression.isBlank() ? null : SchemaExpression.canonical(expression);
    }

    private static String action(String action) {
        return action == null || action.equals("NO ACTION") ? "RESTRICT" : action;
    }

    private static List<String> names(String csv) {
        return List.of(csv.toLowerCase(Locale.ROOT).split("\\s*,\\s*"));
    }

    private static List<String> triggerBody(String body) {
        var tokens = SchemaExpression.tokens(body.strip().replaceFirst(";$", ""));
        if (tokens.size() > 2 && tokens.subList(0, 3).equals(List.of("signal", "sqlstate", "value"))) {
            tokens.remove(2);
        }
        return tokens;
    }

    private static String read(Path directory, String version) {
        try (var files = Files.newDirectoryStream(directory, version + "__*.sql")) {
            var iterator = files.iterator();
            assertThat(iterator.hasNext()).as("%s 迁移文件存在", version).isTrue();
            var file = iterator.next();
            assertThat(iterator.hasNext()).as("%s 迁移文件唯一", version).isFalse();
            return Files.readString(file).replaceFirst("^\\uFEFF", "").replaceAll("(?m)^\\h*--.*\\R", "");
        } catch (IOException e) {
            throw new UncheckedIOException("读取 " + version + " 迁移失败", e);
        }
    }
}
