package com.banking.transactionsservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** The 503 drill filter is opt-in: it must not exist unless error-spike.enabled=true. */
class ErrorSpikeFilterConditionTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ErrorSpikeFilter.class);

    @Test
    void offWhenThePropertyIsMissing() {
        runner.run(context -> assertThat(context).doesNotHaveBean(ErrorSpikeFilter.class));
    }

    @Test
    void offWhenFalse() {
        runner.withPropertyValues("error-spike.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ErrorSpikeFilter.class));
    }

    @Test
    void onOnlyWhenTrue() {
        runner.withPropertyValues("error-spike.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(ErrorSpikeFilter.class));
    }
}
