package com.banking.transactionsservice.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** In-memory H2 (PostgreSQL mode) loaded with the limits and FX tables, plus a settable clock. */
public final class LimitsTestSupport {
    private LimitsTestSupport() {}

    public static DataSource database() {
        return database(10000);
    }

    public static DataSource database(int lockTimeoutMillis) {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=" + lockTimeoutMillis + ";INIT=CREATE SCHEMA IF NOT EXISTS transactions_service");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(24);
        var source = new HikariDataSource(config);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V11__Limits_and_fx_quotes.sql")).execute(source);
        return source;
    }

    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        public MutableClock(Instant start) {
            now = new AtomicReference<>(start);
        }

        public void advance(java.time.Duration by) {
            now.updateAndGet(current -> current.plus(by));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
