package com.example.postgresmcp.mcp;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpArg;
import org.springframework.ai.mcp.annotation.McpPrompt;
import org.springframework.ai.mcp.annotation.McpResource;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.postgresmcp.config.PostgresMcpProperties;
import com.example.postgresmcp.guardrail.SqlGuardrailService;
import com.example.postgresmcp.guardrail.SqlGuardrailService.GuardedQuery;

/**
 * MCP resources, tools and prompts for exploring PostgreSQL read-only.
 * <p>
 * Every database call runs inside the read-only {@link TransactionTemplate} ({@code readOnlyTx}), every schema
 * is checked against {@code mcp.postgres.allowed-schemas}, and every free-form SQL statement passes
 * {@link SqlGuardrailService}. Tool errors are thrown as {@link McpToolException} /
 * {@link IllegalArgumentException} so the client receives {@code isError: true} with an actionable message.
 */
@Component
public class PostgresMcpComponent {

    private static final Logger log = LoggerFactory.getLogger(PostgresMcpComponent.class);

    static final int SELECT_DEFAULT_LIMIT = 50;
    static final int SELECT_MAX_LIMIT = SqlGuardrailService.MAX_ROWS;

    private static final Set<String> COMPARISON_OPS = Set.of("=", "!=", "<>", "<", "<=", ">", ">=");
    private static final Set<String> NULL_OPS = Set.of("IS NULL", "IS NOT NULL");
    private static final Set<String> LIKE_OPS = Set.of("LIKE", "ILIKE");
    private static final List<String> SUPPORTED_OPS =
            List.of("=", "!=", "<", "<=", ">", ">=", "LIKE", "ILIKE", "IS NULL", "IS NOT NULL");

    private static final Pattern STARTS_WITH_EXPLAIN = Pattern.compile("^\\s*EXPLAIN\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTAINS_ANALYZE = Pattern.compile("\\bANALY[SZ]E\\b", Pattern.CASE_INSENSITIVE);

    private final JdbcClient jdbc;
    private final TransactionTemplate readOnlyTx;
    private final SqlGuardrailService guardrail;
    private final PostgresMcpProperties properties;

    public PostgresMcpComponent(JdbcClient jdbc, TransactionTemplate readOnlyTx, SqlGuardrailService guardrail,
                                PostgresMcpProperties properties) {
        this.jdbc = jdbc;
        this.readOnlyTx = readOnlyTx;
        this.guardrail = guardrail;
        this.properties = properties;
    }

    // ================================================================== resources

    @McpResource(uri = "db://schema/overview",
            name = "schema_overview",
            title = "Database schema overview (public)",
            description = "Tables and views in the public schema with comments, columns, data types, nullability, "
                    + "primary keys and foreign keys. Use db://schema/overview/{schema} for another allowed schema.",
            mimeType = "text/markdown")
    public String schemaOverview() {
        return schemaOverview(PostgresMcpProperties.DEFAULT_SCHEMA);
    }

    @McpResource(uri = "db://schema/overview/{schema}",
            name = "schema_overview_by_schema",
            title = "Database schema overview (any allowed schema)",
            description = "Tables and views in the given allowed schema with comments, columns, data types, "
                    + "nullability, primary keys and foreign keys.",
            mimeType = "text/markdown")
    public String schemaOverview(String schema) {
        String resolved;
        try {
            resolved = properties.requireAllowedSchema(schema);
        } catch (IllegalArgumentException e) {
            return "# Schema overview unavailable\n\n" + e.getMessage() + "\n";
        }
        try {
            return inReadOnlyTx(() -> renderOverview(resolved));
        } catch (RuntimeException e) {
            log.error("Failed to build schema overview for {}", resolved, e);
            return "# Schema overview unavailable\n\n" + e.getMessage() + "\n";
        }
    }

    private String renderOverview(String schema) {
        List<TableSummary> relations = queryTables(schema);
        Map<String, List<ColumnMeta>> columnsByTable = queryColumns(schema, null).stream()
                .collect(Collectors.groupingBy(ColumnMeta::tableName, LinkedHashMap::new, Collectors.toList()));
        List<KeyColumn> keys = queryKeys(schema, null);

        StringBuilder md = new StringBuilder("# Schema overview (").append(schema).append(")\n\n");
        if (relations.isEmpty()) {
            md.append("_No tables or views found in schema '").append(schema)
              .append("', or the database role has no SELECT grants on it._\n");
        }
        for (TableSummary rel : relations) {
            md.append("## ").append(rel.name()).append(" (").append(rel.type()).append(")\n\n");
            if (rel.comment() != null) {
                md.append(rel.comment()).append("\n\n");
            }
            md.append("| column | type | nullable | default | key | comment |\n")
              .append("|---|---|---|---|---|---|\n");
            for (ColumnMeta col : columnsByTable.getOrDefault(rel.name(), List.of())) {
                md.append("| ").append(col.name())
                  .append(" | ").append(col.dataType())
                  .append(" | ").append(col.nullable() ? "yes" : "no")
                  .append(" | ").append(nullToEmpty(col.defaultValue()))
                  .append(" | ").append(keyLabel(keys, rel.name(), col.name()))
                  .append(" | ").append(nullToEmpty(col.comment()))
                  .append(" |\n");
            }
            md.append('\n');
        }

        md.append("## Foreign keys\n\n");
        List<KeyColumn> fks = keys.stream().filter(KeyColumn::isForeignKey).toList();
        if (fks.isEmpty()) {
            md.append("_None._\n");
        }
        for (KeyColumn fk : fks) {
            md.append("- ").append(fk.tableName()).append('.').append(fk.columnName())
              .append(" → ").append(fk.foreignTarget())
              .append(" (").append(fk.constraintName()).append(")\n");
        }
        return md.toString();
    }

    // ================================================================== list_schemas

    public record SchemaInfo(String schema, String comment) {
    }

    @McpTool(name = "list_schemas",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "List the database schemas this server is allowed to expose (the configured allowlist "
                    + "intersected with information_schema.schemata), with their comments.")
    public List<SchemaInfo> listSchemas() {
        return inReadOnlyTx(() -> jdbc.sql("""
                        SELECT s.schema_name, obj_description(n.oid, 'pg_namespace') AS comment
                        FROM information_schema.schemata s
                        JOIN pg_namespace n ON n.nspname = s.schema_name
                        WHERE s.schema_name IN (:allowed)
                        ORDER BY s.schema_name
                        """)
                .param("allowed", properties.allowedSchemas())
                .query((rs, i) -> new SchemaInfo(rs.getString("schema_name"), rs.getString("comment")))
                .list());
    }

    // ================================================================== list_tables

    public record TableSummary(String name, String type, Long approxRowCount, String comment) {
    }

    @McpTool(name = "list_tables",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "List tables and views in a schema with type (TABLE or VIEW), approximate row count "
                    + "(from PostgreSQL statistics, not an exact COUNT; null for views) and the object's comment.")
    public List<TableSummary> listTables(
            @McpToolParam(description = "Schema name (default 'public'); must be one returned by list_schemas",
                    required = false) String schema) {
        String resolved = properties.requireAllowedSchema(schema);
        return inReadOnlyTx(() -> queryTables(resolved));
    }

    private List<TableSummary> queryTables(String schema) {
        return jdbc.sql("""
                        SELECT t.table_name,
                               CASE WHEN t.table_type = 'VIEW' THEN 'VIEW' ELSE 'TABLE' END AS type,
                               CASE WHEN t.table_type = 'VIEW' THEN NULL
                                    WHEN c.reltuples >= 0 THEN c.reltuples::bigint
                                    ELSE s.n_live_tup END AS approx_rows,
                               obj_description(c.oid, 'pg_class') AS comment
                        FROM information_schema.tables t
                        JOIN pg_namespace n ON n.nspname = t.table_schema
                        JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = t.table_name
                        LEFT JOIN pg_stat_user_tables s ON s.relid = c.oid
                        WHERE t.table_schema = :schema AND t.table_type IN ('BASE TABLE', 'VIEW')
                        ORDER BY t.table_name
                        """)
                .param("schema", schema)
                .query((rs, i) -> new TableSummary(rs.getString("table_name"), rs.getString("type"),
                        nullableLong(rs, "approx_rows"), rs.getString("comment")))
                .list();
    }

    // ================================================================== describe_table

    public record ColumnInfo(String name, String dataType, boolean nullable, String defaultValue, String comment,
                             boolean primaryKey, String references) {
    }

    public record TableDescription(String schema, String table, String type, String comment,
                                   List<ColumnInfo> columns, List<String> primaryKey, List<String> foreignKeys) {
    }

    @McpTool(name = "describe_table",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "Describe a table or view: columns, data types, nullability, defaults, column comments, "
                    + "primary key and foreign keys.")
    public TableDescription describeTable(
            @McpToolParam(description = "Table or view name, e.g. 'customers'", required = true) String table,
            @McpToolParam(description = "Schema name (default 'public'); must be one returned by list_schemas",
                    required = false) String schema) {
        String resolvedSchema = properties.requireAllowedSchema(schema);
        return inReadOnlyTx(() -> {
            Relation rel = requireRelation(resolvedSchema, table);
            List<KeyColumn> keys = queryKeys(resolvedSchema, rel.name());
            List<String> pk = keys.stream().filter(k -> !k.isForeignKey()).map(KeyColumn::columnName).toList();
            List<String> fks = keys.stream().filter(KeyColumn::isForeignKey)
                    .map(k -> k.columnName() + " -> " + k.foreignTarget()).toList();
            List<ColumnInfo> columns = new ArrayList<>();
            for (ColumnMeta c : rel.columns().values()) {
                String ref = keys.stream()
                        .filter(k -> k.isForeignKey() && k.columnName().equals(c.name()))
                        .map(KeyColumn::foreignTarget).findFirst().orElse(null);
                columns.add(new ColumnInfo(c.name(), c.dataType(), c.nullable(), c.defaultValue(), c.comment(),
                        pk.contains(c.name()), ref));
            }
            return new TableDescription(resolvedSchema, rel.name(), rel.type(), rel.comment(), columns, pk, fks);
        });
    }

    // ================================================================== select_rows

    /*
     * Every component of a record used as tool input carries @McpToolParam. Spring AI 2.1 otherwise falls back
     * to org.springframework.core.Nullness (Spring Framework 7 only) to decide "required", which fails on Boot 3.5.
     */

    /** A filter condition; {@code value} is ignored for IS NULL / IS NOT NULL. */
    public record RowFilter(
            @McpToolParam(description = "Column name", required = true) String column,
            @McpToolParam(description = "One of =, !=, <, <=, >, >=, LIKE, ILIKE, IS NULL, IS NOT NULL",
                    required = true) String op,
            @McpToolParam(description = "Value (string, number or boolean), cast to the column type; "
                    + "omit for IS NULL / IS NOT NULL", required = false) Object value) {

        /** Convenience for text values. */
        public RowFilter(String column, String op, String value) {
            this(column, op, (Object) value);
        }
    }

    /** A sort key; {@code direction} is ASC (default) or DESC. */
    public record SortKey(
            @McpToolParam(description = "Column name", required = true) String column,
            @McpToolParam(description = "ASC (default) or DESC", required = false) String direction) {
    }

    public record QueryResult(String executedSql, int offset, int rowCount, Integer nextOffset,
                              List<Map<String, Object>> rows) {
    }

    @McpTool(name = "select_rows",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "Safely select rows from one table or view without writing SQL. Every table and column "
                    + "name is verified against the catalog and all values are bound as parameters. "
                    + "Operators: =, !=, <, <=, >, >=, LIKE, ILIKE, IS NULL, IS NOT NULL. "
                    + "limit defaults to 50 (max 100); page with offset. If nextOffset is set, more rows may exist.")
    public QueryResult selectRows(
            @McpToolParam(description = "Table or view name", required = true) String table,
            @McpToolParam(description = "Schema name (default 'public')", required = false) String schema,
            @McpToolParam(description = "Columns to return; omit for all columns", required = false)
            List<String> columns,
            @McpToolParam(description = "Conditions combined with AND. Each item: {column, op, value}; value is "
                    + "given as text (e.g. '100', '2026-01-31', 'DELIVERED') and cast to the column type; "
                    + "omit value for IS NULL / IS NOT NULL", required = false)
            List<RowFilter> filters,
            @McpToolParam(description = "Sort keys. Each item: {column, direction} with direction ASC or DESC",
                    required = false)
            List<SortKey> orderBy,
            @McpToolParam(description = "Maximum rows to return (default 50, max 100)", required = false)
            Integer limit,
            @McpToolParam(description = "Rows to skip for paging (default 0)", required = false) Integer offset) {

        String resolvedSchema = properties.requireAllowedSchema(schema);
        int effectiveLimit = limit == null ? SELECT_DEFAULT_LIMIT : limit;
        if (effectiveLimit < 1) {
            throw new IllegalArgumentException("limit must be between 1 and " + SELECT_MAX_LIMIT + " (got " + limit + ").");
        }
        effectiveLimit = Math.min(effectiveLimit, SELECT_MAX_LIMIT);
        int effectiveOffset = offset == null ? 0 : offset;
        if (effectiveOffset < 0) {
            throw new IllegalArgumentException("offset must be >= 0 (got " + offset + ").");
        }
        final int lim = effectiveLimit;
        final int off = effectiveOffset;

        return inReadOnlyTx(() -> {
            Relation rel = requireRelation(resolvedSchema, table);
            Map<String, Object> params = new LinkedHashMap<>();
            StringBuilder sql = new StringBuilder("SELECT ");

            if (columns == null || columns.isEmpty()) {
                sql.append('*');
            } else {
                sql.append(columns.stream().map(c -> quoteIdent(requireColumn(rel, c, "columns").name()))
                        .collect(Collectors.joining(", ")));
            }
            sql.append(" FROM ").append(quoteIdent(rel.schema())).append('.').append(quoteIdent(rel.name()));

            if (filters != null && !filters.isEmpty()) {
                List<String> conditions = new ArrayList<>();
                for (int i = 0; i < filters.size(); i++) {
                    conditions.add(buildCondition(rel, filters.get(i), "f" + i, params));
                }
                sql.append(" WHERE ").append(String.join(" AND ", conditions));
            }

            if (orderBy != null && !orderBy.isEmpty()) {
                List<String> sorts = new ArrayList<>();
                for (SortKey key : orderBy) {
                    if (key == null) {
                        throw new IllegalArgumentException("orderBy contains an empty entry; use {column, direction}.");
                    }
                    ColumnMeta col = requireColumn(rel, key.column(), "orderBy");
                    String dir = key.direction() == null || key.direction().isBlank()
                            ? "ASC" : key.direction().strip().toUpperCase(Locale.ROOT);
                    if (!dir.equals("ASC") && !dir.equals("DESC")) {
                        throw new IllegalArgumentException("orderBy direction must be ASC or DESC (got '"
                                + key.direction() + "') for column '" + col.name() + "'.");
                    }
                    sorts.add(quoteIdent(col.name()) + " " + dir);
                }
                sql.append(" ORDER BY ").append(String.join(", ", sorts));
            }

            sql.append(" LIMIT :limit OFFSET :offset");
            params.put("limit", lim);
            params.put("offset", off);

            String finalSql = sql.toString();
            log.debug("select_rows SQL: {} params: {}", finalSql, params);
            List<Map<String, Object>> rows = jdbc.sql(finalSql).params(params).query().listOfRows()
                    .stream().map(PostgresMcpComponent::toJsonFriendly).toList();
            return new QueryResult(finalSql, off, rows.size(), rows.size() == lim ? off + lim : null, rows);
        });
    }

    private String buildCondition(Relation rel, RowFilter filter, String paramName, Map<String, Object> params) {
        if (filter == null) {
            throw new IllegalArgumentException("filters contains an empty entry; use {column, op, value}.");
        }
        ColumnMeta col = requireColumn(rel, filter.column(), "filters");
        String op = filter.op() == null ? "" : filter.op().strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        String column = quoteIdent(col.name());

        if (NULL_OPS.contains(op)) {
            return column + " " + op;
        }
        if (!COMPARISON_OPS.contains(op) && !LIKE_OPS.contains(op)) {
            throw new IllegalArgumentException("Operator '" + filter.op() + "' is not supported for column '"
                    + col.name() + "'. Supported operators: " + SUPPORTED_OPS + ".");
        }
        if (filter.value() == null) {
            throw new IllegalArgumentException("Filter on '" + col.name() + "' with operator " + op
                    + " needs a value. To match missing values use op 'IS NULL'.");
        }
        Object raw = filter.value();
        if (!(raw instanceof String || raw instanceof Number || raw instanceof Boolean)) {
            throw new IllegalArgumentException("Filter value for '" + col.name() + "' must be a string, number or "
                    + "boolean (got " + raw.getClass().getSimpleName() + ").");
        }
        // Bind as text and let PostgreSQL cast it to the column type below.
        params.put(paramName, raw instanceof BigDecimal bd ? bd.toPlainString() : raw.toString());
        if (LIKE_OPS.contains(op)) {
            return "CAST(" + column + " AS text) " + op + " :" + paramName;
        }
        String sqlOp = op.equals("!=") ? "<>" : op;
        // Cast the bound text to the column's own type, taken from the catalog and quoted as identifiers.
        return column + " " + sqlOp + " CAST(:" + paramName + " AS "
                + quoteIdent(col.udtSchema()) + "." + quoteIdent(col.udtName()) + ")";
    }

    // ================================================================== explain_query

    public record ExplainResult(String format, String query, String plan) {
    }

    @McpTool(name = "explain_query",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "Show PostgreSQL's execution plan for a read-only SELECT/WITH query using plain EXPLAIN "
                    + "(no ANALYZE), so the query itself is not executed. Do not include EXPLAIN in the sql.")
    public ExplainResult explainQuery(
            @McpToolParam(description = "One SELECT or WITH statement, without EXPLAIN and without a semicolon",
                    required = true) String sql,
            @McpToolParam(description = "Plan format: TEXT (default) or JSON", required = false) String format) {
        if (sql != null && STARTS_WITH_EXPLAIN.matcher(sql).find()) {
            throw new IllegalArgumentException("Send the query without the EXPLAIN keyword; explain_query adds "
                    + "EXPLAIN (FORMAT ...) itself.");
        }
        if (sql != null && CONTAINS_ANALYZE.matcher(sql).find()) {
            throw new IllegalArgumentException("ANALYZE is not allowed: it would execute the query. "
                    + "explain_query only returns the estimated plan.");
        }
        String fmt = format == null || format.isBlank() ? "TEXT" : format.strip().toUpperCase(Locale.ROOT);
        if (!fmt.equals("TEXT") && !fmt.equals("JSON")) {
            throw new IllegalArgumentException("format must be TEXT or JSON (got '" + format + "').");
        }
        GuardedQuery guarded = guardrail.validate(sql);
        String explainSql = "EXPLAIN (FORMAT " + fmt + ") " + guarded.originalSql();
        List<Object> lines = inReadOnlyTx(() -> jdbc.sql(explainSql).query().singleColumn());
        String plan = lines.stream().map(String::valueOf).collect(Collectors.joining("\n"));
        return new ExplainResult(fmt, guarded.originalSql(), plan);
    }

    // ================================================================== table_stats

    public record IndexInfo(String name, String definition) {
    }

    public record TableStats(String schema, String table, Long approxRowCount,
                             String totalSize, String tableSize, String indexSize,
                             long totalBytes, long tableBytes, long indexBytes,
                             Long liveTuples, Long deadTuples,
                             String lastAnalyze, String lastAutoanalyze,
                             List<IndexInfo> indexes) {
    }

    @McpTool(name = "table_stats",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "Storage and statistics for a table: total/table/index size, approximate row count, "
                    + "live and dead tuples, last (auto)analyze time and index definitions.")
    public TableStats tableStats(
            @McpToolParam(description = "Table name", required = true) String table,
            @McpToolParam(description = "Schema name (default 'public')", required = false) String schema) {
        String resolvedSchema = properties.requireAllowedSchema(schema);
        return inReadOnlyTx(() -> {
            Relation rel = requireRelation(resolvedSchema, table);
            if (rel.type().equals("VIEW")) {
                throw new IllegalArgumentException("'" + rel.name() + "' is a view and has no storage statistics. "
                        + "Use describe_table for its columns, or table_stats on its underlying tables.");
            }
            List<IndexInfo> indexes = jdbc.sql("""
                            SELECT indexname, indexdef FROM pg_indexes
                            WHERE schemaname = :schema AND tablename = :table
                            ORDER BY indexname
                            """)
                    .param("schema", rel.schema()).param("table", rel.name())
                    .query((rs, i) -> new IndexInfo(rs.getString("indexname"), rs.getString("indexdef")))
                    .list();
            return jdbc.sql("""
                            SELECT CASE WHEN c.reltuples >= 0 THEN c.reltuples::bigint END AS approx_rows,
                                   pg_total_relation_size(c.oid) AS total_bytes,
                                   pg_size_pretty(pg_total_relation_size(c.oid)) AS total_size,
                                   pg_relation_size(c.oid) AS table_bytes,
                                   pg_size_pretty(pg_relation_size(c.oid)) AS table_size,
                                   pg_indexes_size(c.oid) AS index_bytes,
                                   pg_size_pretty(pg_indexes_size(c.oid)) AS index_size,
                                   s.n_live_tup, s.n_dead_tup, s.last_analyze, s.last_autoanalyze
                            FROM pg_class c
                            JOIN pg_namespace n ON n.oid = c.relnamespace
                            LEFT JOIN pg_stat_user_tables s ON s.relid = c.oid
                            WHERE n.nspname = :schema AND c.relname = :table
                            """)
                    .param("schema", rel.schema()).param("table", rel.name())
                    .query((rs, i) -> new TableStats(rel.schema(), rel.name(),
                            nullableLong(rs, "approx_rows"),
                            rs.getString("total_size"), rs.getString("table_size"), rs.getString("index_size"),
                            rs.getLong("total_bytes"), rs.getLong("table_bytes"), rs.getLong("index_bytes"),
                            nullableLong(rs, "n_live_tup"), nullableLong(rs, "n_dead_tup"),
                            stringOrNull(rs.getObject("last_analyze")), stringOrNull(rs.getObject("last_autoanalyze")),
                            indexes))
                    .single();
        });
    }

    // ================================================================== run_readonly_query

    @McpTool(name = "run_readonly_query",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false),
            description = "Run a single read-only SQL query (SELECT or WITH). No semicolons, DDL or DML. "
                    + "At most 100 rows are returned per call; if nextOffset is set, call again with that offset "
                    + "for the next page (add ORDER BY for stable paging). Read db://schema/overview or call "
                    + "describe_table first to get exact table and column names.")
    public QueryResult runReadonlyQuery(
            @McpToolParam(description = "One SELECT or WITH statement without a trailing semicolon, "
                    + "e.g. SELECT status, COUNT(*) FROM orders GROUP BY status", required = true) String sql,
            @McpToolParam(description = "Rows to skip for paging (default 0, must be >= 0)", required = false)
            Integer offset) {
        GuardedQuery guarded = guardrail.validate(sql, offset == null ? 0 : offset);
        List<Map<String, Object>> rows = inReadOnlyTx(() -> jdbc.sql(guarded.executableSql())
                .param(SqlGuardrailService.OFFSET_PARAM, guarded.offset())
                .query().listOfRows()
                .stream().map(PostgresMcpComponent::toJsonFriendly).toList());
        log.debug("run_readonly_query returned {} rows at offset {}", rows.size(), guarded.offset());
        Integer next = rows.size() >= guarded.maxRows() ? guarded.offset() + guarded.maxRows() : null;
        return new QueryResult(guarded.originalSql(), guarded.offset(), rows.size(), next, rows);
    }

    // ================================================================== prompt

    @McpPrompt(name = "explore_dataset",
            title = "Explore the dataset",
            description = "Guides the assistant through inspecting the schema and summarizing key metrics of the database.")
    public String exploreDataset(
            @McpArg(name = "focus", description = "Optional area to focus on, e.g. 'revenue by country'", required = false) String focus) {
        String focusLine = (focus == null || focus.isBlank())
                ? ""
                : "\nPay particular attention to: " + focus.strip() + "\n";
        return """
                You are exploring a PostgreSQL database through a read-only MCP server.
                %s
                1. First read the resource db://schema/overview to learn every table, view, column, data type,
                   comment and foreign key in the public schema. Call list_schemas to see other allowed schemas and
                   read db://schema/overview/{schema} for each one you need. Never guess names.
                2. Call list_tables to see object types and approximate sizes; use table_stats for storage details.
                3. Compute key metrics:
                   - use select_rows for simple filtered lookups (no SQL needed, values are bound safely);
                   - use run_readonly_query (single SELECT/WITH, no semicolons, 100 rows per call, page with offset)
                     for aggregates such as row counts, distributions of categorical columns, totals/averages/ranges
                     of numeric columns, date ranges and trends, and relationships across foreign keys;
                   - use explain_query if a query looks expensive.
                4. If a call is rejected or fails, read the error message, fix the request and retry.
                5. Finish with a concise summary: what the dataset contains, the key metrics with their numbers,
                   notable patterns or data-quality issues, and 3 suggested follow-up questions.
                """.formatted(focusLine);
    }

    // ================================================================== catalog helpers

    record ColumnMeta(String tableName, String name, String dataType, String udtSchema, String udtName,
                      boolean nullable, String defaultValue, String comment) {
    }

    record Relation(String schema, String name, String type, String comment, Map<String, ColumnMeta> columns) {
    }

    record KeyColumn(String tableName, String constraintName, String type, String columnName,
                     String foreignSchema, String foreignTable, String foreignColumn) {

        boolean isForeignKey() {
            return "f".equals(type);
        }

        String foreignTarget() {
            return foreignSchema + "." + foreignTable + "." + foreignColumn;
        }
    }

    /** Looks up a table or view in an (already allowed) schema, or fails with the list of valid names. */
    private Relation requireRelation(String schema, String table) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("table is required. Call list_tables to see the available tables.");
        }
        String name = table.strip();
        List<Map<String, Object>> rel = jdbc.sql("""
                        SELECT t.table_type,
                               obj_description(format('%I.%I', t.table_schema, t.table_name)::regclass, 'pg_class') AS comment
                        FROM information_schema.tables t
                        WHERE t.table_schema = :schema AND t.table_name = :table
                          AND t.table_type IN ('BASE TABLE', 'VIEW')
                        """)
                .param("schema", schema).param("table", name)
                .query().listOfRows();
        if (rel.isEmpty()) {
            List<String> known = queryTables(schema).stream().map(TableSummary::name).toList();
            throw new IllegalArgumentException("Table or view '" + name + "' was not found in schema '" + schema
                    + "'. Available: " + known + ". Names are case-sensitive as stored (usually lower case).");
        }
        Map<String, ColumnMeta> columns = new LinkedHashMap<>();
        for (ColumnMeta c : queryColumns(schema, name)) {
            columns.put(c.name(), c);
        }
        String type = "VIEW".equals(rel.get(0).get("table_type")) ? "VIEW" : "TABLE";
        return new Relation(schema, name, type, (String) rel.get(0).get("comment"), columns);
    }

    private static ColumnMeta requireColumn(Relation rel, String column, String where) {
        ColumnMeta meta = column == null ? null : rel.columns().get(column.strip());
        if (meta == null) {
            throw new IllegalArgumentException("Unknown column '" + column + "' in " + where + " for "
                    + rel.schema() + "." + rel.name() + ". Valid columns: " + rel.columns().keySet() + ".");
        }
        return meta;
    }

    /** Columns of one table, or of every table/view in the schema when {@code table} is null. */
    private List<ColumnMeta> queryColumns(String schema, String table) {
        return jdbc.sql("""
                        SELECT col.table_name, col.column_name, col.data_type, col.udt_schema, col.udt_name,
                               col.is_nullable, col.column_default,
                               col_description(format('%I.%I', col.table_schema, col.table_name)::regclass,
                                               col.ordinal_position::int) AS comment
                        FROM information_schema.columns col
                        WHERE col.table_schema = :schema
                          AND (CAST(:table AS text) IS NULL OR col.table_name = :table)
                        ORDER BY col.table_name, col.ordinal_position
                        """)
                .param("schema", schema).param("table", table)
                .query((rs, i) -> new ColumnMeta(rs.getString("table_name"), rs.getString("column_name"),
                        rs.getString("data_type"), rs.getString("udt_schema"), rs.getString("udt_name"),
                        "YES".equals(rs.getString("is_nullable")), rs.getString("column_default"),
                        rs.getString("comment")))
                .list();
    }

    /**
     * Primary- and foreign-key columns from pg_catalog. (information_schema.table_constraints only lists
     * constraints on tables the current role can write to, so it shows nothing to a SELECT-only role.)
     */
    private List<KeyColumn> queryKeys(String schema, String table) {
        return jdbc.sql("""
                        SELECT rel.relname AS table_name, con.conname, con.contype, att.attname AS column_name,
                               fns.nspname AS foreign_schema, frel.relname AS foreign_table,
                               fatt.attname AS foreign_column
                        FROM pg_constraint con
                        JOIN pg_class rel ON rel.oid = con.conrelid
                        JOIN pg_namespace ns ON ns.oid = rel.relnamespace
                        CROSS JOIN LATERAL unnest(con.conkey, con.confkey) WITH ORDINALITY AS k(attnum, fattnum, ord)
                        JOIN pg_attribute att ON att.attrelid = con.conrelid AND att.attnum = k.attnum
                        LEFT JOIN pg_class frel ON frel.oid = con.confrelid
                        LEFT JOIN pg_namespace fns ON fns.oid = frel.relnamespace
                        LEFT JOIN pg_attribute fatt ON fatt.attrelid = con.confrelid AND fatt.attnum = k.fattnum
                        WHERE ns.nspname = :schema AND con.contype IN ('p', 'f')
                          AND (CAST(:table AS text) IS NULL OR rel.relname = :table)
                        ORDER BY rel.relname, con.contype DESC, con.conname, k.ord
                        """)
                .param("schema", schema).param("table", table)
                .query((rs, i) -> new KeyColumn(rs.getString("table_name"), rs.getString("conname"),
                        rs.getString("contype"), rs.getString("column_name"), rs.getString("foreign_schema"),
                        rs.getString("foreign_table"), rs.getString("foreign_column")))
                .list();
    }

    private static String keyLabel(List<KeyColumn> keys, String table, String column) {
        return keys.stream()
                .filter(k -> table.equals(k.tableName()) && column.equals(k.columnName()))
                .map(k -> k.isForeignKey() ? "FK → " + k.foreignTarget() : "PK")
                .distinct()
                .collect(Collectors.joining(", "));
    }

    // ================================================================== execution helpers

    /** Runs database work inside the read-only transaction and converts failures into actionable tool errors. */
    private <T> T inReadOnlyTx(Supplier<T> work) {
        try {
            return readOnlyTx.execute(status -> work.get());
        } catch (CannotGetJdbcConnectionException | CannotCreateTransactionException e) {
            log.warn("Database connection failed: {}", rootMessage(e));
            throw new McpToolException("Cannot connect to PostgreSQL: " + rootMessage(e)
                    + ". Nothing was executed; check that the database is running and DB_URL/DB_USER/DB_PASSWORD are correct.", e);
        } catch (DataAccessException | TransactionException e) {
            log.warn("Database call failed: {}", rootMessage(e));
            throw new McpToolException("PostgreSQL error: " + rootMessage(e)
                    + ". Fix the request and retry; use describe_table to check table and column names.", e);
        }
    }

    static String quoteIdent(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : value.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Keeps JSON-native values and turns everything else (timestamps, PGobject, arrays...) into strings. */
    private static Map<String, Object> toJsonFriendly(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            if (v == null || v instanceof String || v instanceof Boolean
                    || v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Double
                    || v instanceof Float) {
                out.put(k, v);
            } else if (v instanceof BigDecimal bd) {
                out.put(k, bd.toPlainString());
            } else {
                out.put(k, v.toString());
            }
        });
        return out;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
