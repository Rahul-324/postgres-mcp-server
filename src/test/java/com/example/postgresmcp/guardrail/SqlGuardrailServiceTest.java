package com.example.postgresmcp.guardrail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.example.postgresmcp.guardrail.SqlGuardrailService.GuardedQuery;
import com.example.postgresmcp.guardrail.SqlGuardrailService.SqlGuardrailException;

class SqlGuardrailServiceTest {

    private final SqlGuardrailService guardrail = new SqlGuardrailService();

    @Nested
    class AcceptsReadOnlyQueries {

        @ParameterizedTest
        @ValueSource(strings = {
                "SELECT * FROM customers",
                "  select id, email from customers where country = 'India'",
                "WITH t AS (SELECT customer_id, SUM(total_amount) s FROM orders GROUP BY 1) SELECT * FROM t",
                "(SELECT 1) UNION ALL (SELECT 2)",
                "SELECT total_amount::text FROM orders",
                "SELECT '10:30' AS t, 'a;b' AS s, 'DROP TABLE x' AS harmless_literal",
                "SELECT \"update\" FROM \"weird table\""
        })
        void validSelectAndWith(String sql) {
            GuardedQuery q = guardrail.validate(sql);
            assertThat(q.originalSql()).isEqualTo(sql.strip());
        }

        @Test
        void wrapsQueryWithHardRowCapAndBoundOffset() {
            GuardedQuery q = guardrail.validate("SELECT * FROM orders LIMIT 5000");
            assertThat(q.executableSql())
                    .isEqualTo("SELECT * FROM (\nSELECT * FROM orders LIMIT 5000\n) AS _mcp_page LIMIT 100 OFFSET :offset");
            assertThat(q.maxRows()).isEqualTo(100);
            assertThat(q.offset()).isZero();
        }

        @Test
        void keepsRequestedOffset() {
            GuardedQuery q = guardrail.validate("SELECT * FROM orders", 200);
            assertThat(q.offset()).isEqualTo(200);
            assertThat(q.executableSql()).endsWith("LIMIT 100 OFFSET :offset");
        }

        @Test
        void stripsComments() {
            GuardedQuery q = guardrail.validate("-- top comment\nSELECT 1 /* inline */ AS one -- trailing");
            assertThat(q.originalSql()).doesNotContain("--").doesNotContain("/*").contains("SELECT 1").contains("AS one");
        }
    }

    @Nested
    class RejectsUnsafeInput {

        @ParameterizedTest
        @ValueSource(strings = {
                "INSERT INTO customers (full_name) VALUES ('x')",
                "UPDATE orders SET status = 'DELIVERED'",
                "DELETE FROM orders",
                "DROP TABLE orders",
                "ALTER TABLE orders ADD COLUMN x int",
                "TRUNCATE orders",
                "GRANT ALL ON orders TO public",
                "COPY orders TO '/tmp/x.csv'",
                "CREATE TABLE x (id int)"
        })
        void ddlAndDmlStatements(String sql) {
            assertThatThrownBy(() -> guardrail.validate(sql)).isInstanceOf(SqlGuardrailException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d",
                "SELECT * INTO new_table FROM orders",
                "SELECT * FROM orders FOR UPDATE",
                "SELECT pg_sleep(10)",
                "SELECT set_config('statement_timeout', '0', false)"
        })
        void writesHiddenInsideSelect(String sql) {
            assertThatThrownBy(() -> guardrail.validate(sql)).isInstanceOf(SqlGuardrailException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "SELECT 1; DROP TABLE orders",
                "SELECT 1;",
                "SELECT 1 /* x */; DELETE FROM orders"
        })
        void semicolons(String sql) {
            assertThatThrownBy(() -> guardrail.validate(sql))
                    .isInstanceOf(SqlGuardrailException.class)
                    .hasMessageContaining("Semicolons");
        }

        @Test
        void commentCannotHideASecondStatement() {
            // The ';' is inside a comment, so it is removed rather than executed.
            GuardedQuery q = guardrail.validate("SELECT 1 -- ; DROP TABLE orders");
            assertThat(q.originalSql()).isEqualTo("SELECT 1");
        }

        @Test
        void commentCannotSmuggleKeywordsPastLeadingCheck() {
            assertThatThrownBy(() -> guardrail.validate("/* SELECT */ DELETE FROM orders"))
                    .isInstanceOf(SqlGuardrailException.class)
                    .hasMessageContaining("SELECT or WITH");
        }

        @Test
        void unterminatedCommentOrString() {
            assertThatThrownBy(() -> guardrail.validate("SELECT 1 /* never closed"))
                    .isInstanceOf(SqlGuardrailException.class);
            assertThatThrownBy(() -> guardrail.validate("SELECT 'open"))
                    .isInstanceOf(SqlGuardrailException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "SELECT $$x$$",
                "SELECT * FROM orders WHERE id = $1",
                "SELECT * FROM orders WHERE id = ?",
                "SELECT * FROM orders WHERE id = :id"
        })
        void placeholdersAndDollarQuoting(String sql) {
            assertThatThrownBy(() -> guardrail.validate(sql)).isInstanceOf(SqlGuardrailException.class);
        }

        @Test
        void negativeOffset() {
            assertThatThrownBy(() -> guardrail.validate("SELECT 1", -1))
                    .isInstanceOf(SqlGuardrailException.class)
                    .hasMessageContaining("offset");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   ", "-- only a comment"})
        void emptyQueries(String sql) {
            assertThatThrownBy(() -> guardrail.validate(sql)).isInstanceOf(SqlGuardrailException.class);
        }

        @Test
        void nullQuery() {
            assertThatThrownBy(() -> guardrail.validate(null)).isInstanceOf(SqlGuardrailException.class);
        }

        @Test
        void overlongQuery() {
            String sql = "SELECT '" + "x".repeat(SqlGuardrailService.MAX_SQL_LENGTH) + "'";
            assertThatThrownBy(() -> guardrail.validate(sql)).isInstanceOf(SqlGuardrailException.class);
        }
    }
}
