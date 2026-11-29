package com.banking.transactionsservice.event;

import com.banking.transactionsservice.client.AccountsServiceClient;
import com.banking.transactionsservice.client.FraudServiceClient;
import com.banking.transactionsservice.contract.model.MovementIntent;
import com.banking.transactionsservice.contract.model.MovementMoney;
import com.banking.transactionsservice.service.CustomerMovements;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Runs against real Postgres because the lease relies on row locks and SKIP LOCKED. */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MICROSVC_TX_POSTGRES_URL", matches = ".+")
class TransactionEventOutboxLeasePostgresTest {
    private static final long USER = 81231L;

    @Autowired private TransactionEventOutbox outbox;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerMovements movements;
    @MockitoBean private AccountsServiceClient accounts;
    @MockitoBean private FraudServiceClient fraud;

    @BeforeEach
    void settleOtherRows() {
        retireOwnMovements();
        // claimNext picks the oldest ready row in the table, so park rows left by other tests.
        jdbc.update("""
                UPDATE transactions_service.event_outbox SET published_at = CURRENT_TIMESTAMP
                WHERE published_at IS NULL
                """);
    }

    @AfterEach
    void retireOwnMovements() {
        // Keep these movements away from other tests that drive the movement worker.
        jdbc.update("UPDATE transactions_service.customer_movements SET stage = 'REJECTED' WHERE user_id = ?", USER);
    }

    @Test
    void concurrentRelaysNeverClaimTheSameRow() {
        IntStream.range(0, 5).forEach(i -> submitMovement());

        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<TransactionEventOutbox.Pending>> claims = IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return outbox.claimNext();
                }))
                .toList();
        start.countDown();

        List<TransactionEventOutbox.Pending> won = claims.stream().map(CompletableFuture::join)
                .filter(Objects::nonNull).toList();
        // Only the oldest row is eligible while it is leased, so exactly one relay wins.
        assertEquals(1, won.size());
        assertNull(outbox.claimNext(), "later rows wait while an earlier row is leased");
    }

    @Test
    void expiredLeaseCanBeReclaimedAndTheStaleRelayCannotMarkIt() {
        submitMovement();

        TransactionEventOutbox.Pending first = outbox.claimNext();
        assertNotNull(first);
        assertNull(outbox.claimNext(), "a live lease hides the row");

        jdbc.update("""
                UPDATE transactions_service.event_outbox
                SET claimed_until = clock_timestamp() - INTERVAL '1 second' WHERE id = ?
                """, first.id());

        TransactionEventOutbox.Pending second = outbox.claimNext();
        assertNotNull(second);
        assertEquals(first.id(), second.id());
        assertNotEquals(first.claimToken(), second.claimToken());

        assertFalse(outbox.markPublished(first), "the relay whose lease expired no longer owns the row");
        assertTrue(outbox.markPublished(second));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM transactions_service.event_outbox
                WHERE id = ? AND published_at IS NOT NULL AND claim_token IS NULL
                """, Integer.class, first.id()));
    }

    /** Submitting a movement queues its PENDING lifecycle event in the outbox. */
    private void submitMovement() {
        movements.submit(USER, UUID.randomUUID().toString(),
                new MovementIntent(MovementIntent.TypeEnum.DEPOSIT, new MovementMoney("AUD", "10.00")).toAccountId(91L));
    }
}
