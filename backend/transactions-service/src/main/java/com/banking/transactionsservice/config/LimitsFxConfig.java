package com.banking.transactionsservice.config;

import com.banking.transactionsservice.fx.FxProperties;
import com.banking.transactionsservice.limits.LimitsProperties;
import com.banking.transactionsservice.payees.PayeeProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties({LimitsProperties.class, FxProperties.class, PayeeProperties.class})
public class LimitsFxConfig {

    @Bean
    @ConditionalOnMissingBean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
