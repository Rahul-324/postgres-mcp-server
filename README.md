# postgres-mcp-server

A read-only [Model Context Protocol](https://modelcontextprotocol.io) server that lets an AI assistant (Claude Desktop, Claude Code, any MCP client) explore a PostgreSQL database safely over **STDIO**.

Built with Java 21, Spring Boot 3.5, Spring AI 2.1.0 MCP annotations (`@McpTool`, `@McpResource`, `@McpPrompt`), Spring JDBC and the PostgreSQL driver.

## Architecture

```
 MCP client (Claude Desktop / Claude Code)
        │  JSON-RPC over stdin/stdout
        ▼
┌───────────────────────────── postgres-mcp-server (Spring Boot, no web server) ─────────────────────────────┐
│  PostgresMcpComponent                                                                                      │
│    resources: db://schema/overview, db://schema/overview/{schema}                                          │
│    tools:     list_schemas, list_tables, describe_table, select_rows, explain_query, table_stats,          │
│               run_readonly_query                                                                           │
│    prompt:    explore_dataset                                                                              │
│        │                                                                                                   │
│        ├── PostgresMcpProperties ── schema allowlist (ALLOWED_SCHEMAS)                                     │
│        ├── SqlGuardrailService  ── free-form SQL: single SELECT/WITH, no DDL/DML/;/placeholders,           │
│        │                           wrapped as SELECT * FROM (...) AS _mcp_page LIMIT 100 OFFSET :offset    │
│        └── readOnlyTx (TransactionTemplate, read-only, SET TRANSACTION READ ONLY) ── JdbcClient (15s)      │
└────────────────────────────────────────────────────────────────────────────────────────────────────────────┘
        │  JDBC (HikariCP, read-only connections)
        ▼
 PostgreSQL ── role mcp_readonly: SELECT-only grants, default_transaction_read_only=on, statement_timeout=10s
```

Safety is layered: **allowlisted schemas → catalog-verified identifiers / SQL guardrail → read-only transaction → read-only connection → SELECT-only database role.**

STDIO rules: stdout carries the protocol, so nothing is ever printed to the console. There's no banner and no web server, and all logs go to `logs/mcp-server.log` (relative to the working directory the client starts the server in).

## Capabilities

| Kind | Name | What it does |
|---|---|---|
| Resource | `db://schema/overview` | Markdown overview of the `public` schema: tables, views, comments, columns, types, PK/FK |
| Resource template | `db://schema/overview/{schema}` | Same for any allowed schema |
| Tool | `list_schemas` | Allowed schemas that exist (allowlist ∩ `information_schema.schemata`), with comments |
| Tool | `list_tables` | Tables and views in a schema: `type` (`TABLE`/`VIEW`), approximate row count (`reltuples`), comment |
| Tool | `describe_table` | Columns, types, nullability, defaults, column comments, primary key, foreign keys |
| Tool | `select_rows` | Structured SELECT without writing SQL: `columns`, `filters` (`{column, op, value}`), `orderBy` (`{column, direction}`), `limit` (default 50, max 100), `offset`. Identifiers are verified against the catalog and double-quoted; all values, `LIMIT` and `OFFSET` are bound parameters |
| Tool | `explain_query` | Plain `EXPLAIN (FORMAT TEXT\|JSON)` of a guarded SELECT/WITH; the query isn't executed, and `EXPLAIN`/`ANALYZE` in the input are rejected |
| Tool | `table_stats` | Total/table/index size, approximate rows, live/dead tuples, last (auto)analyze, index definitions |
| Tool | `run_readonly_query` | Free-form SELECT/WITH through the guardrail, 100 rows per call, page with `offset` (`nextOffset` tells you if there may be more) |
| Prompt | `explore_dataset` | Guides the assistant to read the schema overview first, then summarise key metrics |

`select_rows` operators: `=`, `!=`, `<`, `<=`, `>`, `>=`, `LIKE`, `ILIKE`, `IS NULL`, `IS NOT NULL`. Filter values are passed as text and cast to the column's own type (e.g. `"20000"` for a numeric column, `"2026-01-31"` for a date).

Every schema argument (default `public`) must be in the allowlist; otherwise the call fails with a message listing the allowed schemas.

## Configuration

| Environment variable | Default | Purpose |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/mcp_demo` | JDBC URL |
| `DB_USER` | `mcp_readonly` | Database user (use a SELECT-only role) |
| `DB_PASSWORD` | `mcp_secret_pass` | Database password |
| `ALLOWED_SCHEMAS` | `public` | Comma-separated schemas the client may see, e.g. `public,reporting` |

These map to `spring.datasource.*` and `mcp.postgres.allowed-schemas` in `src/main/resources/application.yml`. The default password is for the local demo only. Set `DB_PASSWORD` for anything else.

## Run the demo database

`docker-compose.yml` starts `postgres:16-alpine` with database `mcp_demo` on port 5432, and runs `docker/init.sql` on first start. That script creates:

- `public.customers`, `public.orders`, the view `public.customer_order_summary`
- `reporting.monthly_revenue` (view), and `internal.audit_log` (deliberately **not** granted to the MCP role)
- table, view and column comments, seed rows, and the `mcp_readonly` role with SELECT-only grants

```powershell
docker compose up -d
```

If another PostgreSQL already listens on 5432, stop it or change the port mapping (e.g. `"5433:5432"`) and set `DB_URL=jdbc:postgresql://localhost:5433/mcp_demo`. To re-run the init script, remove the volume: `docker compose down -v`.

To seed an existing PostgreSQL instead, create the database and run the same script as a superuser:

```powershell
psql -U postgres -c "CREATE DATABASE mcp_demo;"
psql -U postgres -d mcp_demo -f docker/init.sql
```

## Build and test

Requires Java 21+ and Maven 3.9+. Integration tests use Testcontainers, so Docker must be running.

```powershell
mvn test
```

```powershell
mvn clean package
```

The tests cover:

- `SqlGuardrailServiceTest`: accepted SELECT/WITH, the 100-row cap, offset handling, DDL/DML rejection, writes hidden inside SELECT, and semicolon/comment/placeholder injection.
- `PostgresMcpComponentIntegrationTest`: runs against PostgreSQL 16 seeded with `docker/init.sql`, connected as `mcp_readonly`. It covers every tool and resource, the schema allowlist, `select_rows` column and operator rejection, `explain_query`, `table_stats`, `run_readonly_query` paging, and read-only transaction enforcement (a write fails inside `readOnlyTx` even on a superuser connection).
- `McpToolSchemaTest`: generates every tool's input schema exactly as Spring AI does at startup.

The jar is `target/postgres-mcp-server-0.0.1-SNAPSHOT.jar`.

## Use with Claude Desktop

Add this to `claude_desktop_config.json` (Windows: `%APPDATA%\Claude\claude_desktop_config.json`, macOS: `~/Library/Application Support/Claude/claude_desktop_config.json`) and restart Claude Desktop. Use the **full path** to the jar; adjust it if your checkout lives elsewhere.

```json
{
  "mcpServers": {
    "postgres": {
      "command": "java",
      "args": [
        "-jar",
        "C:\\springboot_projects\\postgres-mcp-server\\target\\postgres-mcp-server-0.0.1-SNAPSHOT.jar"
      ],
      "env": {
        "DB_URL": "jdbc:postgresql://localhost:5432/mcp_demo",
        "DB_USER": "mcp_readonly",
        "DB_PASSWORD": "mcp_secret_pass",
        "ALLOWED_SCHEMAS": "public,reporting"
      }
    }
  }
}
```

For Claude Code:

```powershell
claude mcp add postgres --env ALLOWED_SCHEMAS=public,reporting -- java -jar C:\springboot_projects\postgres-mcp-server\target\postgres-mcp-server-0.0.1-SNAPSHOT.jar
```

## Notes on versions

Spring AI 2.1.0 is released against Spring Boot 4.2 / Spring Framework 7. This project runs it on Boot 3.5 with two rules, both enforced in code and tests:

- `tools.jackson:jackson-bom` is pinned to 3.1.8 in `pom.xml` so Jackson 3 modules resolve to matching versions.
- Every tool parameter **and every component of a record used as tool input** must carry `@McpToolParam`. Without it, Spring AI calls `org.springframework.core.Nullness` (Framework 7 only), and the server fails to start. `McpToolSchemaTest` catches this.

## Troubleshooting

- **Client shows no tools / server exits immediately**: check `logs/mcp-server.log` in the directory the client launched the server from.
- **`password authentication failed for user "mcp_readonly"`**: the database hasn't been seeded; run `docker compose up -d` or the `psql` commands above.
- **`Schema 'x' is not allowed`**: add it to `ALLOWED_SCHEMAS` and make sure the role has `USAGE` and `SELECT` on it.
