package com.example.postgresmcp.guardrail;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Validates SQL received from MCP clients before it reaches the database.
 * <p>
 * Rules:
 * <ul>
 *   <li>exactly one statement, starting with {@code SELECT} or {@code WITH};</li>
 *   <li>no semicolons, no dollar-quoting and no {@code ?} / {@code :name} placeholders;</li>
 *   <li>no DDL/DML or other state-changing keywords (checked outside string literals and quoted identifiers);</li>
 *   <li>the result is always capped at {@value #MAX_ROWS} rows per call by wrapping the query in an outer
 *       {@code LIMIT 100 OFFSET :offset}; callers page with {@code offset}.</li>
 * </ul>
 * This is a first line of defence; the database role {@code mcp_readonly} and read-only connections are the second.
 */
@Service
public class SqlGuardrailService {

    public static final int MAX_ROWS = 100;
    public static final int MAX_SQL_LENGTH = 10_000;

    private static final Logger log = LoggerFactory.getLogger(SqlGuardrailService.class);

    /** Keywords that must never appear in a read-only query. */
    static final List<String> BLOCKED_KEYWORDS = List.of(
            "INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "TRUNCATE", "GRANT", "COPY",
            // extra state-changing or session-changing statements
            "CREATE", "REVOKE", "MERGE", "UPSERT", "CALL", "EXECUTE", "DO", "VACUUM", "ANALYZE", "ANALYSE",
            "REINDEX", "CLUSTER", "LOCK", "REFRESH", "COMMENT", "SECURITY", "SET", "RESET",
            "LISTEN", "NOTIFY", "PREPARE", "DEALLOCATE", "DISCARD", "IMPORT", "LOAD",
            // SELECT ... INTO creates a table
            "INTO");

    private static final Pattern BLOCKED_PATTERN = Pattern.compile(
            "\\b(" + String.join("|", BLOCKED_KEYWORDS) + ")\\b", Pattern.CASE_INSENSITIVE);

    /** Name of the bound paging parameter in {@link GuardedQuery#executableSql()}. */
    public static final String OFFSET_PARAM = "offset";

    /** A {@code :name} placeholder (but not a {@code ::type} cast), which would clash with the bound :offset. */
    private static final Pattern NAMED_PLACEHOLDER = Pattern.compile("(?<!:):(?=[A-Za-z0-9_])");

    private static final Pattern LEADING_KEYWORD = Pattern.compile("^\\s*\\(*\\s*(SELECT|WITH)\\b",
            Pattern.CASE_INSENSITIVE);

    /** Functions that can read files, sleep or otherwise reach outside a plain query. */
    private static final Pattern BLOCKED_FUNCTIONS = Pattern.compile(
            "\\b(pg_sleep\\w*|pg_read_file|pg_read_binary_file|pg_ls_dir|pg_stat_file|lo_import|lo_export"
                    + "|dblink\\w*|pg_terminate_backend|pg_cancel_backend|pg_reload_conf|set_config)\\s*\\(",
            Pattern.CASE_INSENSITIVE);

    /** Validates the SQL for the first page (offset 0). */
    public GuardedQuery validate(String rawSql) {
        return validate(rawSql, 0);
    }

    /**
     * Validates the SQL and returns the statement to execute (comments removed, row cap and paging applied).
     * The executable SQL contains the named parameter {@code :offset}, which the caller binds to
     * {@link GuardedQuery#offset()}.
     *
     * @throws SqlGuardrailException with an actionable message when the SQL or offset is rejected
     */
    public GuardedQuery validate(String rawSql, int offset) {
        if (offset < 0) {
            throw reject("offset must be >= 0 (got " + offset + "). Use 0 for the first page, then 100, 200, ...");
        }
        if (rawSql == null || rawSql.isBlank()) {
            throw reject("Query is empty. Provide a single SELECT or WITH statement, e.g. SELECT * FROM customers.");
        }
        if (rawSql.length() > MAX_SQL_LENGTH) {
            throw reject("Query is longer than " + MAX_SQL_LENGTH + " characters. Simplify it or split the question into smaller queries.");
        }

        Scanned scanned = scan(rawSql);
        String sql = scanned.withoutComments().strip();
        String masked = scanned.masked();

        if (sql.isEmpty()) {
            throw reject("Query contains only comments. Provide a single SELECT or WITH statement.");
        }
        if (masked.indexOf(';') >= 0) {
            throw reject("Semicolons are not allowed. Send exactly one statement and drop any trailing ';'.");
        }
        if (masked.indexOf('$') >= 0) {
            throw reject("Dollar-quoted strings and positional parameters ($1, $$...$$) are not allowed. Inline literal values using single quotes.");
        }
        if (masked.indexOf('?') >= 0) {
            throw reject("'?' placeholders and JSONB ?-operators are not allowed. Inline literal values; for JSONB use jsonb_exists(col, 'key').");
        }
        if (NAMED_PLACEHOLDER.matcher(masked).find()) {
            throw reject("Named placeholders like :name are not allowed. Inline literal values; '::type' casts are fine, "
                    + "and write array slices with spaces, e.g. arr[1 : 2].");
        }
        if (!LEADING_KEYWORD.matcher(masked).find()) {
            throw reject("Only read-only queries are allowed: the statement must start with SELECT or WITH.");
        }

        Matcher blocked = BLOCKED_PATTERN.matcher(masked);
        if (blocked.find()) {
            String keyword = blocked.group(1).toUpperCase(Locale.ROOT);
            throw reject("Keyword '" + keyword + "' is not allowed: this server only runs read-only SELECT/WITH queries. "
                    + "Remove it (if it is a column or table name, wrap it in double quotes).");
        }
        Matcher function = BLOCKED_FUNCTIONS.matcher(masked);
        if (function.find()) {
            throw reject("Function '" + function.group(1) + "' is not allowed. Use plain SELECT queries over the allowed schemas.");
        }

        // Always enforce the cap with an outer LIMIT; an inner, smaller LIMIT still applies.
        // The newline before ')' guards against a trailing line comment the scanner could not see.
        String paged = "SELECT * FROM (\n" + sql + "\n) AS _mcp_page LIMIT " + MAX_ROWS + " OFFSET :" + OFFSET_PARAM;
        log.debug("Guardrail accepted query (offset {}): {}", offset, sql);
        return new GuardedQuery(sql, paged, MAX_ROWS, offset);
    }

    private SqlGuardrailException reject(String message) {
        log.info("Guardrail rejected query: {}", message);
        return new SqlGuardrailException(message);
    }

    /**
     * Single pass over the SQL producing two views:
     * the SQL with comments removed (strings intact, to execute), and a masked copy in which comments,
     * string literals and quoted identifiers are blanked (to check for keywords and forbidden characters).
     */
    static Scanned scan(String sql) {
        StringBuilder clean = new StringBuilder(sql.length());
        StringBuilder masked = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';

            if (c == '-' && next == '-') {                       // line comment
                int end = sql.indexOf('\n', i);
                i = end < 0 ? n : end;
                clean.append(' ');
                masked.append(' ');
            } else if (c == '/' && next == '*') {                // block comment (Postgres allows nesting)
                int depth = 1;
                i += 2;
                while (i < n && depth > 0) {
                    if (sql.startsWith("/*", i)) { depth++; i += 2; }
                    else if (sql.startsWith("*/", i)) { depth--; i += 2; }
                    else { i++; }
                }
                if (depth > 0) {
                    throw new SqlGuardrailException("Unterminated /* comment. Close it with */ or remove it.");
                }
                clean.append(' ');
                masked.append(' ');
            } else if (c == '\'' || c == '"') {                  // string literal or quoted identifier
                int start = i;
                i++;
                while (i < n) {
                    if (sql.charAt(i) == c) {
                        if (i + 1 < n && sql.charAt(i + 1) == c) { i += 2; continue; } // escaped quote
                        break;
                    }
                    i++;
                }
                if (i >= n) {
                    throw new SqlGuardrailException("Unterminated " + (c == '\'' ? "string literal" : "quoted identifier")
                            + ". Check that every " + c + " is closed.");
                }
                i++; // closing quote
                clean.append(sql, start, i);
                masked.append(c).append(c);
            } else {
                clean.append(c);
                masked.append(c);
                i++;
            }
        }
        return new Scanned(clean.toString(), masked.toString());
    }

    record Scanned(String withoutComments, String masked) {
    }

    /**
     * A query that passed the guardrail.
     *
     * @param originalSql the validated statement (comments removed)
     * @param executableSql the statement to run, wrapped with the row cap and a {@code :offset} parameter
     * @param maxRows the enforced row cap per call
     * @param offset the value to bind to {@code :offset}
     */
    public record GuardedQuery(String originalSql, String executableSql, int maxRows, int offset) {
    }

    /** Thrown when a query is rejected; the message is meant to be shown to the MCP client. */
    public static class SqlGuardrailException extends RuntimeException {
        public SqlGuardrailException(String message) {
            super(message);
        }
    }
}
