package com.example.postgresmcp.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import com.example.postgresmcp.config.ReadOnlyTransactionConfig;
import com.example.postgresmcp.guardrail.SqlGuardrailService.SqlGuardrailException;
import com.example.postgresmcp.mcp.PostgresMcpComponent.QueryResult;
import com.example.postgresmcp.mcp.PostgresMcpComponent.RowFilter;
import com.example.postgresmcp.mcp.PostgresMcpComponent.SchemaInfo;
import com.example.postgresmcp.mcp.PostgresMcpComponent.SortKey;
import com.example.postgresmcp.mcp.PostgresMcpComponent.TableDescription;
import com.example.postgresmcp.mcp.PostgresMcpComponent.TableStats;
import com.example.postgresmcp.mcp.PostgresMcpComponent.TableSummary;

/**
 * Runs every tool against PostgreSQL 16 seeded with docker/init.sql, connected as the real
 * read-only role {@code mcp_readonly} (so catalog visibility and grants match production).
 * The STDIO MCP transport is disabled here: it would read the test JVM's stdin and write to its stdout.
 */
@Testcontainers
@SpringBootTest(properties = {
        "spring.ai.mcp.server.enabled=false",
        "mcp.postgres.allowed-schemas=public,reporting"
})
class PostgresMcpComponentIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("mcp_demo")
            .withCopyFileToContainer(MountableFile.forHostPath("docker/init.sql"),
                    "/docker-entrypoint-initdb.d/01-init.sql");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "mcp_readonly");
        registry.add("spring.datasource.password", () -> "mcp_secret_pass");
    }

    @Autowired
    PostgresMcpComponent mcp;

    @Autowired
    TransactionTemplate readOnlyTx;

    @Autowired
    JdbcClient jdbc;

    @Nested
    class ListSchemas {

        @Test
        void returnsOnlyAllowlistedSchemas() {
            List<String> names = mcp.listSchemas().stream().map(SchemaInfo::schema).toList();
            assertThat(names).containsExactly("public", "reporting");
        }

        @Test
        void includesSchemaComments() {
            assertThat(mcp.listSchemas())
                    .contains(new SchemaInfo("reporting", "Read-only reporting views"));
        }
    }

    @Nested
    class ListTables {

        @Test
        void returnsTablesAndViewsWithCommentsAndRowEstimates() {
            List<TableSummary> tables = mcp.listTables(null);

            assertThat(tables).extracting(TableSummary::name)
                    .containsExactly("customer_order_summary", "customers", "orders");
            assertThat(tables).filteredOn(t -> t.name().equals("customer_order_summary")).singleElement()
                    .satisfies(v -> {
                        assertThat(v.type()).isEqualTo("VIEW");
                        assertThat(v.approxRowCount()).isNull();
                        assertThat(v.comment()).contains("excluding cancelled");
                    });
            assertThat(tables).filteredOn(t -> t.name().equals("customers")).singleElement()
                    .satisfies(t -> {
                        assertThat(t.type()).isEqualTo("TABLE");
                        assertThat(t.approxRowCount()).isEqualTo(8L);
                        assertThat(t.comment()).isEqualTo("People who have placed at least one order");
                    });
        }

        @Test
        void listsOtherAllowedSchema() {
            assertThat(mcp.listTables("reporting"))
                    .containsExactly(new TableSummary("monthly_revenue", "VIEW", null,
                            "Revenue per calendar month, excluding cancelled orders"));
        }

        @Test
        void rejectsSchemaOutsideAllowlist() {
            assertThatThrownBy(() -> mcp.listTables("internal"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not allowed")
                    .hasMessageContaining("[public, reporting]");
        }
    }

    @Nested
    class DescribeTable {

        @Test
        void returnsColumnsKeysAndComments() {
            TableDescription orders = mcp.describeTable("orders", "public");

            assertThat(orders.type()).isEqualTo("TABLE");
            assertThat(orders.comment()).contains("order line");
            assertThat(orders.primaryKey()).containsExactly("id");
            assertThat(orders.foreignKeys()).containsExactly("customer_id -> public.customers.id");
            assertThat(orders.columns()).filteredOn(c -> c.name().equals("status")).singleElement()
                    .satisfies(c -> {
                        assertThat(c.nullable()).isFalse();
                        assertThat(c.comment()).contains("DELIVERED");
                    });
            assertThat(orders.columns()).filteredOn(c -> c.name().equals("customer_id")).singleElement()
                    .satisfies(c -> assertThat(c.references()).isEqualTo("public.customers.id"));
        }

        @Test
        void describesViews() {
            TableDescription view = mcp.describeTable("customer_order_summary", null);
            assertThat(view.type()).isEqualTo("VIEW");
            assertThat(view.columns()).extracting(PostgresMcpComponent.ColumnInfo::name)
                    .contains("customer_id", "total_spent");
        }

        @Test
        void unknownTableListsAlternatives() {
            assertThatThrownBy(() -> mcp.describeTable("invoices", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not found")
                    .hasMessageContaining("orders");
        }

        @Test
        void rejectsSchemaOutsideAllowlist() {
            assertThatThrownBy(() -> mcp.describeTable("audit_log", "internal"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not allowed");
        }
    }

    @Nested
    class SelectRows {

        @Test
        void filtersSortsAndProjectsWithBoundValues() {
            QueryResult r = mcp.selectRows("orders", null, List.of("id", "total_amount"),
                    List.of(new RowFilter("status", "=", "DELIVERED")),
                    List.of(new SortKey("total_amount", "desc")), null, null);

            assertThat(r.rowCount()).isEqualTo(5);
            assertThat(r.rows().get(0)).containsOnly(Map.entry("id", 5), Map.entry("total_amount", "15999.00"));
            assertThat(r.executedSql())
                    .isEqualTo("SELECT \"id\", \"total_amount\" FROM \"public\".\"orders\" WHERE \"status\" = "
                            + "CAST(:f0 AS \"pg_catalog\".\"varchar\") ORDER BY \"total_amount\" DESC LIMIT :limit OFFSET :offset");
            assertThat(r.nextOffset()).isNull();
        }

        @Test
        void castsTextValuesToColumnTypes() {
            QueryResult r = mcp.selectRows("orders", "public", null,
                    List.of(new RowFilter("total_amount", ">=", (Object) 20000),
                            new RowFilter("order_date", "<", "2026-11-01")),
                    null, null, null);
            assertThat(r.rows()).extracting(row -> row.get("product_name"))
                    .containsExactlyInAnyOrder("Laptop Pro 14", "Tablet Air");
        }

        @Test
        void supportsNullAndPatternOperators() {
            assertThat(mcp.selectRows("customers", null, List.of("full_name"),
                    List.of(new RowFilter("city", "is null", null)), null, null, null).rows())
                    .containsExactly(Map.of("full_name", "Sofia Rossi"));

            assertThat(mcp.selectRows("orders", null, List.of("product_name"),
                    List.of(new RowFilter("product_name", "ILIKE", "%laptop%")), null, null, null).rows())
                    .containsExactly(Map.of("product_name", "Laptop Pro 14"));
        }

        @Test
        void pagesWithLimitAndOffset() {
            QueryResult first = mcp.selectRows("orders", null, List.of("id"), null,
                    List.of(new SortKey("id", null)), 5, 0);
            QueryResult last = mcp.selectRows("orders", null, List.of("id"), null,
                    List.of(new SortKey("id", "ASC")), 5, 10);

            assertThat(first.rows()).extracting(row -> row.get("id")).containsExactly(1, 2, 3, 4, 5);
            assertThat(first.nextOffset()).isEqualTo(5);
            assertThat(last.rows()).extracting(row -> row.get("id")).containsExactly(11, 12);
            assertThat(last.nextOffset()).isNull();
        }

        @Test
        void capsLimitAtOneHundred() {
            QueryResult r = mcp.selectRows("orders", null, null, null, null, 5000, null);
            assertThat(r.rowCount()).isEqualTo(12);
        }

        @Test
        void queriesViewsInOtherAllowedSchema() {
            assertThat(mcp.selectRows("monthly_revenue", "reporting", null, null, null, null, null).rowCount())
                    .isPositive();
        }

        @Test
        void rejectsUnknownColumnsEverywhere() {
            assertThatThrownBy(() -> mcp.selectRows("orders", null, List.of("id", "secret"), null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown column 'secret'");
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null,
                    List.of(new RowFilter("id\" = 1 OR \"1", "=", "1")), null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown column");
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null, null,
                    List.of(new SortKey("random()", "ASC")), null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown column");
        }

        @Test
        void rejectsUnsupportedOperatorsAndDirections() {
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null,
                    List.of(new RowFilter("id", "= 1; DROP TABLE orders; --", "1")), null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not supported");
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null,
                    List.of(new RowFilter("id", "IN", "1")), null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not supported");
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null, null,
                    List.of(new SortKey("id", "DESC NULLS FIRST; --")), null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ASC or DESC");
        }

        @Test
        void injectionInValuesIsTreatedAsData() {
            QueryResult r = mcp.selectRows("customers", null, null,
                    List.of(new RowFilter("full_name", "=", "x' OR '1'='1")), null, null, null);
            assertThat(r.rowCount()).isZero();
        }

        @Test
        void rejectsBadLimitsAndSchema() {
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null, null, null, 0, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> mcp.selectRows("orders", null, null, null, null, null, -5))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> mcp.selectRows("audit_log", "internal", null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not allowed");
        }
    }

    @Nested
    class ExplainQuery {

        @Test
        void returnsTextPlan() {
            PostgresMcpComponent.ExplainResult r =
                    mcp.explainQuery("SELECT * FROM orders WHERE customer_id = 1", null);
            assertThat(r.format()).isEqualTo("TEXT");
            assertThat(r.plan()).contains("Scan").contains("orders");
        }

        @Test
        void returnsJsonPlan() {
            PostgresMcpComponent.ExplainResult r = mcp.explainQuery("SELECT COUNT(*) FROM customers", "json");
            assertThat(r.format()).isEqualTo("JSON");
            assertThat(r.plan()).startsWith("[").contains("\"Plan\"");
        }

        @Test
        void rejectsExplainAnalyzeAndWrites() {
            assertThatThrownBy(() -> mcp.explainQuery("EXPLAIN SELECT 1", null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("without the EXPLAIN");
            assertThatThrownBy(() -> mcp.explainQuery("SELECT 1 /* analyze */", null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ANALYZE");
            assertThatThrownBy(() -> mcp.explainQuery("DELETE FROM orders", null))
                    .isInstanceOf(SqlGuardrailException.class);
            assertThatThrownBy(() -> mcp.explainQuery("SELECT 1", "YAML"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TEXT or JSON");
        }
    }

    @Nested
    class TableStatsTool {

        @Test
        void returnsSizesTupleCountsAndIndexes() {
            TableStats s = mcp.tableStats("orders", null);

            assertThat(s.approxRowCount()).isEqualTo(12L);
            assertThat(s.totalBytes()).isPositive();
            assertThat(s.totalBytes()).isGreaterThanOrEqualTo(s.tableBytes() + s.indexBytes());
            assertThat(s.totalSize()).isNotBlank();
            assertThat(s.indexes()).extracting(PostgresMcpComponent.IndexInfo::name)
                    .contains("orders_pkey", "idx_orders_customer_id", "idx_orders_order_date");
            assertThat(s.indexes()).allSatisfy(i -> assertThat(i.definition()).startsWith("CREATE"));
            assertThat(s.lastAnalyze()).isNotNull();
        }

        @Test
        void rejectsViewsAndDisallowedSchemas() {
            assertThatThrownBy(() -> mcp.tableStats("customer_order_summary", null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is a view");
            assertThatThrownBy(() -> mcp.tableStats("audit_log", "internal"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not allowed");
        }
    }

    @Nested
    class RunReadonlyQuery {

        @Test
        void capsEachPageAtOneHundredRows() {
            String sql = "SELECT g AS n FROM generate_series(1, 250) AS g ORDER BY g";

            QueryResult page1 = mcp.runReadonlyQuery(sql, null);
            QueryResult page3 = mcp.runReadonlyQuery(sql, 200);

            assertThat(page1.rowCount()).isEqualTo(100);
            assertThat(page1.rows().get(0)).containsEntry("n", 1);
            assertThat(page1.nextOffset()).isEqualTo(100);
            assertThat(page3.rowCount()).isEqualTo(50);
            assertThat(page3.rows().get(0)).containsEntry("n", 201);
            assertThat(page3.nextOffset()).isNull();
        }

        @Test
        void pagesRealTables() {
            QueryResult r = mcp.runReadonlyQuery("SELECT id FROM orders ORDER BY id", 10);
            assertThat(r.offset()).isEqualTo(10);
            assertThat(r.rows()).extracting(row -> row.get("id")).containsExactly(11, 12);
        }

        @Test
        void rejectsNegativeOffsetAndUnsafeSql() {
            assertThatThrownBy(() -> mcp.runReadonlyQuery("SELECT 1", -1)).isInstanceOf(SqlGuardrailException.class);
            assertThatThrownBy(() -> mcp.runReadonlyQuery("SELECT 1; DROP TABLE orders", null))
                    .isInstanceOf(SqlGuardrailException.class);
        }

        @Test
        void reportsSqlErrorsActionably() {
            assertThatThrownBy(() -> mcp.runReadonlyQuery("SELECT no_such_column FROM orders", null))
                    .isInstanceOf(McpToolException.class)
                    .hasMessageContaining("no_such_column");
        }
    }

    @Nested
    class Resources {

        @Test
        void overviewCoversTablesViewsCommentsAndForeignKeys() {
            String md = mcp.schemaOverview();
            assertThat(md).contains("## customers (TABLE)", "## customer_order_summary (VIEW)",
                    "Order value in INR", "FK → public.customers.id", "orders.customer_id → public.customers.id");
        }

        @Test
        void overviewForOtherSchemaAndRejection() {
            assertThat(mcp.schemaOverview("reporting")).contains("## monthly_revenue (VIEW)");
            assertThat(mcp.schemaOverview("internal")).contains("not allowed").doesNotContain("audit_log");
        }
    }

    @Nested
    class ReadOnlyTransactions {

        @Test
        void templateIsReadOnly() {
            assertThat(readOnlyTx.isReadOnly()).isTrue();
            String flag = readOnlyTx.execute(s -> jdbc.sql("SHOW transaction_read_only").query(String.class).single());
            assertThat(flag).isEqualTo("on");
        }

        /**
         * Uses a plain superuser connection (no Hikari read-only flag, no role default), so the only thing that
         * can block the write is the read-only transaction configured by {@link ReadOnlyTransactionConfig}.
         */
        @Test
        void readOnlyTransactionBlocksWritesEvenForSuperuser() {
            DriverManagerDataSource superuser = new DriverManagerDataSource(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
            ReadOnlyTransactionConfig config = new ReadOnlyTransactionConfig();
            TransactionTemplate tx = config.readOnlyTx(config.transactionManager(superuser));
            JdbcClient client = JdbcClient.create(superuser);

            assertThatThrownBy(() -> tx.execute(s ->
                    client.sql("CREATE TABLE should_not_exist (id int)").update()))
                    .isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("read-only transaction");

            Integer exists = client.sql("SELECT COUNT(*) FROM pg_class WHERE relname = 'should_not_exist'")
                    .query(Integer.class).single();
            assertThat(exists).isZero();
        }
    }
}
