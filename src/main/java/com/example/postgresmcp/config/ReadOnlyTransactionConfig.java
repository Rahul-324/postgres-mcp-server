package com.example.postgresmcp.config;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only transaction layer: every database call made by the MCP component runs inside
 * {@code readOnlyTx.execute(...)}, so PostgreSQL itself rejects any write even if SQL slipped past the guardrail.
 */
@Configuration(proxyBeanMethods = false)
public class ReadOnlyTransactionConfig {

    /** Seconds before a read-only transaction is rolled back. */
    static final int TX_TIMEOUT_SECONDS = 30;

    /**
     * Replaces Boot's default transaction manager so that read-only transactions are enforced on the
     * server with {@code SET TRANSACTION READ ONLY}, not just flagged on the JDBC connection.
     */
    @Bean
    public JdbcTransactionManager transactionManager(DataSource dataSource) {
        JdbcTransactionManager tm = new JdbcTransactionManager(dataSource);
        tm.setEnforceReadOnly(true);
        return tm;
    }

    @Bean
    public TransactionTemplate readOnlyTx(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setTimeout(TX_TIMEOUT_SECONDS);
        return template;
    }
}
