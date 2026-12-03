package com.banking.payments.sftp;

import com.banking.payments.settlement.BusinessDay;
import com.banking.payments.settlement.Reconciliation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;

/**
 * SFTP wiring, active only with {@code SFTP_ENABLED=true} in the clearing and reconciliation profiles. The reconciliation job polls statements in; the
 * clearing simulator (standing in for the bank) delivers statements out and collects acknowledgements.
 */
@Configuration(proxyBeanMethods = false)
@Profile("clearing | reconciliation")
@ConditionalOnProperty(name = "sftp.enabled", havingValue = "true")
class SftpConfiguration {
    @Bean
    @ConditionalOnMissingBean
    Clock sftpClock() {
        return Clock.systemUTC();
    }

    @Bean
    @Profile("reconciliation")
    SftpInboundProcessor sftpInboundProcessor(SftpFileExchange exchange, JdbcTemplate db, TransactionTemplate transaction,
                                              Clock clock) {
        return new SftpInboundProcessor(exchange, new JdbcFileExchangeLedger(db, "payments"), transaction, clock);
    }

    @Bean
    @Profile("reconciliation")
    Camt053StatementHandler camt053StatementHandler(Reconciliation reconciliation, BusinessDay calendar, Clock clock,
                                                    @Value("${SFTP_STATEMENT_ACCOUNT:062000-000001}") String statementAccount) {
        return new Camt053StatementHandler(reconciliation, calendar, clock, statementAccount);
    }

    @Bean
    @Profile("clearing")
    SftpOutboundSender sftpOutboundSender(SftpFileExchange exchange, JdbcTemplate db, TransactionTemplate transaction,
                                          Clock clock) {
        return new SftpOutboundSender(exchange, new JdbcFileExchangeLedger(db, "clearing"), transaction, clock);
    }
}
