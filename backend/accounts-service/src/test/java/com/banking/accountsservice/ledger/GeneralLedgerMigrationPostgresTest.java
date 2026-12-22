package com.banking.accountsservice.ledger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Upgrading an existing database: V1 to V6 are applied and accounts are seeded (zero, positive, negative and
 * two currencies), then V7 runs. Every account must reconcile straight away. Runs in its own throwaway
 * database, created and dropped with the credentials of MICROSVC_ACCOUNTS_POSTGRES_URL.
 */
@EnabledIfEnvironmentVariable(named = "MICROSVC_ACCOUNTS_POSTGRES_URL", matches = ".+")
class GeneralLedgerMigrationPostgresTest {
    @Test
    void ledgerConversionReconcilesEverySeededAccount() {
        String baseUrl = System.getenv("MICROSVC_ACCOUNTS_POSTGRES_URL");
        String user = System.getenv().getOrDefault("MICROSVC_POSTGRES_USER", "postgres");
        String password = System.getenv().getOrDefault("MICROSVC_POSTGRES_PASSWORD", "");
        String database = "gl_migration_" + UUID.randomUUID().toString().replace("-", "");
        String query = baseUrl.contains("?") ? baseUrl.substring(baseUrl.indexOf('?')) : "";
        String hostPart = baseUrl.substring(0, baseUrl.lastIndexOf('/', baseUrl.contains("?") ? baseUrl.indexOf('?') : baseUrl.length()) + 1);
        var admin = new JdbcTemplate(new DriverManagerDataSource(baseUrl, user, password));
        admin.execute("CREATE DATABASE " + database);
        try {
            var dataSource = new DriverManagerDataSource(hostPart + database + query, user, password);
            Flyway before = Flyway.configure().dataSource(dataSource).schemas("accounts_service")
                    .locations("classpath:db/migration").target("6").load();
            before.migrate();

            var jdbc = new JdbcTemplate(dataSource);
            // The non-negative CHECK is dropped so the conversion's negative branch is exercised too.
            jdbc.execute("ALTER TABLE accounts_service.accounts DROP CONSTRAINT chk_balance_non_negative");
            jdbc.update("""
                    INSERT INTO accounts_service.accounts (user_id, account_number, account_type, balance, currency) VALUES
                    (9001, '990000000001', 'CHECKING', 0.00, 'USD'),
                    (9001, '990000000002', 'SAVINGS', 1234.56, 'USD'),
                    (9002, '990000000003', 'CHECKING', 40.00, 'AUD'),
                    (9002, '990000000004', 'CREDIT', -75.25, 'EUR'),
                    (9003, '990000000005', 'INVESTMENT', 99999999999999999.99, 'USD')
                    """);
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'accounts_service' AND table_name = 'journal_lines'",
                    Integer.class));

            // Stops before V13, which re-creates that CHECK and would refuse the negative balance planted above.
            Flyway.configure().dataSource(dataSource).schemas("accounts_service")
                    .locations("classpath:db/migration").target("12").load().migrate();

            var reconciliation = new LedgerReconciliation(jdbc, Clock.systemUTC(), new SimpleMeterRegistry());
            var result = reconciliation.check();
            assertTrue(result.consistent(), () -> "drift after V7: " + result.drifts() + " " + result.trialBalanceBreaks());
            assertTrue(result.accountsChecked() >= 5);
            // Zero balances get no entry; every other account got exactly one conversion entry.
            assertEquals(0, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM accounts_service.journal_lines l JOIN accounts_service.accounts a ON a.id = l.customer_account_id
                    WHERE a.account_number = '990000000001'
                    """, Integer.class));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM accounts_service.journal_entries e
                    WHERE e.source = 'GL_CONVERSION' AND e.id IN (SELECT entry_id FROM accounts_service.journal_lines l
                        JOIN accounts_service.accounts a ON a.id = l.customer_account_id WHERE a.account_number = '990000000004')
                    """, Integer.class));
            // The negative balance is a debit to the customer leg.
            assertEquals("D", jdbc.queryForObject("""
                    SELECT l.side FROM accounts_service.journal_lines l JOIN accounts_service.accounts a ON a.id = l.customer_account_id
                    WHERE a.account_number = '990000000004'
                    """, String.class));
            assertEquals(0, new BigDecimal("0").compareTo(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(CASE side WHEN 'D' THEN amount ELSE -amount END), 0) FROM accounts_service.journal_lines
                    """, BigDecimal.class)));
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }
}
