package com.banking.accountsservice.service;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.repository.AccountRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StatementExportServiceTest {
    @Test
    void balanceAndPostingsAreReadInOneRepeatableReadSnapshot() throws Exception {
        var tx = StatementExportService.class.getMethod("generateStatement", Long.class, Long.class)
                .getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.readOnly()).isTrue();
        assertThat(tx.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    @Test
    void exportReadsTheStatementThroughTheTransactionalProxy() {
        var service = new StatementExportService();
        var proxy = mock(StatementExportService.class);
        when(proxy.generateStatement(12L, 7L)).thenReturn(Map.of("accountId", 12L));
        ReflectionTestUtils.setField(service, "self", proxy);

        // No object store is configured, so the upload fails; the statement was still read through the proxy.
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> service.exportStatement(12L, 7L));
        org.mockito.Mockito.verify(proxy).generateStatement(12L, 7L);
    }

    @Test
    void writesOwnedStatementToConfiguredPathStyleEndpoint() throws Exception {
        var repository = mock(AccountRepository.class);
        var account = new Account(7L, "100000000012", new BigDecimal("40.00"), "SAVINGS");
        account.setId(12L);
        when(repository.findByIdAndUserId(12L, 7L)).thenReturn(Optional.of(account));

        var path = new AtomicReference<String>();
        var object = new AtomicReference<JsonNode>();
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/statements-test/", exchange -> {
            try (exchange) {
                if (!"PUT".equals(exchange.getRequestMethod()) ||
                        !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                path.set(exchange.getRequestURI().getPath());
                object.set(new ObjectMapper().readTree(exchange.getRequestBody()));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        fixture.start();
        try {
            var service = new StatementExportService();
            ReflectionTestUtils.setField(service, "accountRepository", repository);
            service.configure("statements-test", "us-east-1", "http://127.0.0.1:" + fixture.getAddress().getPort(),
                    StaticCredentialsProvider.create(AwsBasicCredentials.create("synthetic-access", "synthetic-secret")));

            var key = service.exportStatement(12L, 7L);

            assertThat(key).startsWith("statements/account-12/").endsWith(".json");
            assertThat(path.get()).isEqualTo("/statements-test/" + key);
            assertThat(object.get().get("accountId").asLong()).isEqualTo(12);
            assertThat(object.get().get("userId").asLong()).isEqualTo(7);
            assertThat(object.get().get("currency").asText()).isEqualTo("USD");
            assertThat(object.get().get("balance").decimalValue()).isEqualByComparingTo("40.00");
            assertThat(object.get().get("entries")).isEmpty();
            assertThat(object.get().get("entriesTruncated").asBoolean()).isFalse();
        } finally {
            fixture.stop(0);
        }
    }

    @Test
    void statementListsNewestPostingsOldestFirstAndMarksAFullWindow() {
        var repository = mock(AccountRepository.class);
        var account = new Account(7L, "100000000012", new BigDecimal("40.00"), "SAVINGS");
        account.setId(12L);
        account.setCurrency("AUD");
        when(repository.findByIdAndUserId(12L, 7L)).thenReturn(Optional.of(account));

        var newestFirst = new ArrayList<Map<String, Object>>();
        newestFirst.add(posting(2, "-5.00"));
        newestFirst.add(posting(1, "45.00"));
        var service = new StatementExportService();
        ReflectionTestUtils.setField(service, "accountRepository", repository);
        ReflectionTestUtils.setField(service, "jdbc", new FixedPostings(newestFirst));

        var statement = service.generateStatement(12L, 7L);

        assertThat(statement.get("currency")).isEqualTo("AUD");
        assertThat(statement.get("entriesTruncated")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        var entries = (List<Map<String, Object>>) statement.get("entries");
        assertThat(entries).extracting(entry -> entry.get("id")).containsExactly(1L, 2L);

        var full = new ArrayList<Map<String, Object>>();
        for (int id = StatementExportService.MAX_STATEMENT_ENTRIES + 1; id >= 1; id--) {
            full.add(posting(id, "1.00"));
        }
        ReflectionTestUtils.setField(service, "jdbc", new FixedPostings(full));
        var truncated = service.generateStatement(12L, 7L);
        assertThat(truncated.get("entriesTruncated")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var kept = (List<Map<String, Object>>) truncated.get("entries");
        assertThat(kept).hasSize(StatementExportService.MAX_STATEMENT_ENTRIES);
        assertThat(kept.get(0).get("id")).isEqualTo(2L);
        assertThat(kept.get(kept.size() - 1).get("id")).isEqualTo((long) StatementExportService.MAX_STATEMENT_ENTRIES + 1);
    }

    private static Map<String, Object> posting(long id, String amount) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("amount", amount);
        return entry;
    }

    private static final class FixedPostings extends JdbcTemplate {
        private final List<Map<String, Object>> rows;

        private FixedPostings(List<Map<String, Object>> rows) {
            this.rows = rows;
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            @SuppressWarnings("unchecked")
            var typed = (List<T>) rows;
            return typed;
        }
    }
}
