package com.banking.accountsservice.ledger;

import com.banking.accountsservice.creditcard.CreditCardProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({EodProperties.class, CreditCardProperties.class})
public class LedgerConfig {

    /** Wall clock in the configured business time zone. Tests replace this bean to control the date. */
    @Bean
    public Clock ledgerClock(EodProperties properties) {
        return Clock.system(properties.zone());
    }

    @Bean
    public BusinessCalendar businessCalendar(EodProperties properties) {
        return new BusinessCalendar(properties);
    }
}
