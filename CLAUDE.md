# postgres-mcp-server — strict project rules

## Tech stack (do not change without explicit approval)
- Java 21, Maven
- Spring Boot 3.5.x
- Spring AI 2.1.0 (`spring-ai-starter-mcp-server`, imported via `spring-ai-bom`)
- Spring JDBC (`spring-boot-starter-jdbc`, use `JdbcClient`)
- PostgreSQL JDBC driver

## MCP programming model
- Use Spring AI 2.x annotations only: `@McpTool`, `@McpToolParam`, `@McpResource`, `@McpPrompt`.
- Do NOT register legacy `ToolCallbackProvider` / `MethodToolCallbackProvider` beans.

## STDIO safety (the MCP protocol owns stdout)
- NEVER use `System.out.println`, `System.err.println`, or `e.printStackTrace()`. Use SLF4J loggers.
- `spring.main.web-application-type=none`
- `spring.main.banner-mode=off`
- `logging.pattern.console=` (empty — nothing is logged to the console)
- All logs go to `logs/mcp-server.log`.
- `logback-spring.xml` attaches only the FILE appender (Boot 3.5 would otherwise still create a console appender).

## Compatibility notes
- Spring AI 2.1.0 is released against Spring Boot 4.2 / Jackson 3.1.8. On Boot 3.5 the pom pins `tools.jackson:jackson-bom` to 3.1.8 so Jackson 3 modules don't resolve to mismatched versions. Keep that pin.
- MCP annotations live in `org.springframework.ai.mcp.annotation` and take named attributes (`@McpTool(name = "...")`), not a value.
- Every tool parameter AND every component of a record used as tool input must have `@McpToolParam(required = ...)`. Otherwise Spring AI 2.1 calls `org.springframework.core.Nullness` (Spring Framework 7 only) and startup fails on Boot 3.5. `McpToolSchemaTest` guards this.

## Database access rules
- Every database call goes through `readOnlyTx` (read-only `TransactionTemplate`, `SET TRANSACTION READ ONLY`).
- Every `schema` argument goes through `PostgresMcpProperties.requireAllowedSchema` (`ALLOWED_SCHEMAS`).
- Read keys from `pg_catalog` (`pg_constraint`), not `information_schema.table_constraints`, which hides constraints from SELECT-only roles.
- Integration tests disable the MCP server (`spring.ai.mcp.server.enabled=false`) so STDIO doesn't touch the test JVM's stdin/stdout.

## Database safety
- The server connects as the read-only role `mcp_readonly`.
- Every user-supplied SQL statement must pass `SqlGuardrailService` (single SELECT/WITH, no DDL/DML keywords, no semicolons, LIMIT capped at 100).

## Build
```
mvn clean package -DskipTests
```
