package com.banking.accountsservice.ledger;

import com.banking.accountsservice.dto.AccountCreateRequest;
import com.banking.accountsservice.grpc.LedgerGrpcServer;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Fx;
import com.banking.accountsservice.service.MovementReservations.Movement;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.MovementRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-currency settlement against a real Postgres: the posting, the balance trigger with two currencies, the
 * per-currency trial balance and FX position, and the signed gRPC request. Needs MICROSVC_ACCOUNTS_POSTGRES_URL
 * like GeneralLedgerPostgresTest. The journal is append-only, so the test only ever adds rows.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "movement.secret=synthetic-movement-signing-test-value",
        "spring.datasource.url=${MICROSVC_ACCOUNTS_POSTGRES_URL}",
        "spring.datasource.username=${MICROSVC_POSTGRES_USER:postgres}",
        "spring.datasource.password=${MICROSVC_POSTGRES_PASSWORD:}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.flyway.enabled=true",
        "spring.flyway.url=${MICROSVC_ACCOUNTS_POSTGRES_URL}",
        "spring.flyway.user=${MICROSVC_POSTGRES_USER:postgres}",
        "spring.flyway.password=${MICROSVC_POSTGRES_PASSWORD:}",
        "spring.jpa.hibernate.ddl-auto=validate"
})
@EnabledIfEnvironmentVariable(named = "MICROSVC_ACCOUNTS_POSTGRES_URL", matches = ".+")
class CrossCurrencyPostgresTest {
    private static final long OWNER = 71077L;
    private static final String SECRET = "synthetic-movement-signing-test-value";

    @Autowired private AccountService accounts;
    @Autowired private MovementReservations reservations;
    @Autowired private GeneralLedger ledger;
    @Autowired private LedgerReconciliation reconciliation;
    @Autowired private LedgerGrpcServer grpc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;

    private long account(String balance, String currency) {
        var request = new AccountCreateRequest();
        request.setAccountType("CHECKING");
        request.setCurrency(currency);
        request.setInitialBalance(new BigDecimal(balance));
        return accounts.createAccount(request, OWNER).getId();
    }

    private BigDecimal balance(long id) {
        return jdbc.queryForObject("SELECT balance FROM accounts_service.accounts WHERE id = ?", BigDecimal.class, id);
    }

    private static Fx fx(String credit, String creditCurrency, String rate, UUID quote) {
        return new Fx("USD", new BigDecimal(credit), creditCurrency, new BigDecimal(rate), quote);
    }

    /** Debits minus credits per currency of one GL account, across the whole journal. */
    private Map<String, BigDecimal> glNet(String gl) {
        Map<String, BigDecimal> net = new java.util.TreeMap<>();
        jdbc.query("""
                SELECT currency, SUM(CASE side WHEN 'D' THEN amount ELSE -amount END) AS net
                FROM accounts_service.journal_lines WHERE gl_code = ? GROUP BY currency
                """, rs -> {
            net.put(rs.getString(1), rs.getBigDecimal(2));
        }, gl);
        return net;
    }

    private BigDecimal glNet(String gl, String currency) {
        return glNet(gl).getOrDefault(currency, BigDecimal.ZERO);
    }

    @Test
    void postsOneEntryBalancedInEachCurrencyAndTheFxPositionMovesWithIt() {
        long usd = account("500.00", "USD"), eur = account("0.00", "EUR");
        BigDecimal boughtBefore = glNet("FX_POSITION_BOUGHT", "USD");
        BigDecimal soldBefore = glNet("FX_POSITION_SOLD", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = new Movement(OWNER, usd, eur, new BigDecimal("250.00"));
        Fx fx = fx("230.00", "EUR", "0.92", UUID.randomUUID());

        reservations.apply(op, Action.RESERVE, movement, fx);
        reservations.apply(op, Action.COMMIT, movement, fx);
        reservations.apply(op, Action.COMMIT, movement, fx);

        assertEquals(0, new BigDecimal("250.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("230.00").compareTo(balance(eur)));

        // The entry: four lines, USD lines net to zero and EUR lines net to zero.
        var perCurrency = jdbc.queryForList("""
                SELECT l.currency, SUM(CASE l.side WHEN 'D' THEN l.amount ELSE -l.amount END) AS net, COUNT(*) AS lines
                FROM accounts_service.journal_lines l JOIN accounts_service.journal_entries e ON e.id = l.entry_id
                WHERE e.operation_id = ? GROUP BY l.currency ORDER BY l.currency""", op);
        assertEquals(2, perCurrency.size());
        for (var row : perCurrency) {
            assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) row.get("net")), row.toString());
            assertEquals(2L, ((Number) row.get("lines")).longValue());
        }
        // Trial balance: no currency is out of balance across the whole journal, and no account drifts.
        var result = reconciliation.check();
        assertTrue(result.trialBalanceBreaks().isEmpty(), result.trialBalanceBreaks().toString());
        assertTrue(result.drifts().stream().noneMatch(d -> d.accountId() == usd || d.accountId() == eur));
        // The bank took in 250 USD (credit) and paid out 230 EUR (debit) on the position accounts.
        assertEquals(0, new BigDecimal("-250.00").compareTo(glNet("FX_POSITION_BOUGHT", "USD").subtract(boughtBefore)));
        assertEquals(0, new BigDecimal("230.00").compareTo(glNet("FX_POSITION_SOLD", "EUR").subtract(soldBefore)));
    }

    @Test
    void theBalanceTriggerRefusesAConversionThatSkipsTheFxPositionAccounts() throws SQLException {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        // 10 USD out and 9.20 EUR in, with no FX legs: unbalanced in both currencies.
        SQLException failure = commitFailure(connection -> {
            long entry = entry(connection, "FX_MOVEMENT");
            line(connection, entry, 1, "CUSTOMER_DEPOSITS", usd, "D", "USD", "10.00");
            line(connection, entry, 2, "CUSTOMER_DEPOSITS", eur, "C", "EUR", "9.20");
        });
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("unbalanced"), failure.getMessage());

        // A customer leg in a currency other than the account's is refused even when the entry balances.
        SQLException wrongCurrency = commitFailure(connection -> {
            long entry = entry(connection, "FX_MOVEMENT");
            line(connection, entry, 1, "CUSTOMER_DEPOSITS", usd, "D", "EUR", "9.20");
            line(connection, entry, 2, "FX_POSITION_BOUGHT", null, "C", "EUR", "9.20");
        });
        assertNotNull(wrongCurrency);
        assertTrue(wrongCurrency.getMessage().contains("currency other than the account currency"),
                wrongCurrency.getMessage());
    }

    @Test
    void theJournalStaysAppendOnlyForFxEntries() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = new Movement(OWNER, usd, eur, new BigDecimal("10.00"));
        Fx fx = fx("9.20", "EUR", "0.92", UUID.randomUUID());
        reservations.apply(op, Action.RESERVE, movement, fx);
        reservations.apply(op, Action.COMMIT, movement, fx);
        assertThrows(Exception.class, () -> jdbc.update(
                "UPDATE accounts_service.journal_lines SET amount = 1 WHERE gl_code = 'FX_POSITION_SOLD'"));
        assertThrows(Exception.class, () -> jdbc.update(
                "DELETE FROM accounts_service.journal_entries WHERE operation_id = ?", op));
    }

    @Test
    void theGlCodeCheckKnowsTheFxAccountsButStillRejectsUnknownCodes() throws SQLException {
        SQLException failure = commitFailure(connection -> {
            long entry = entry(connection, "FX_MOVEMENT");
            line(connection, entry, 1, "FX_POSITION_UNKNOWN", null, "D", "USD", "1.00");
        });
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains("journal_line_gl_code"), failure.getMessage());
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.gl_accounts WHERE code LIKE 'FX_POSITION_%'", Integer.class));
    }

    @Test
    void aReversalPutsBothCurrenciesBackAndKeepsTheTrialBalance() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = new Movement(OWNER, usd, eur, new BigDecimal("40.00"));
        Fx fx = fx("36.80", "EUR", "0.92", UUID.randomUUID());
        reservations.apply(op, Action.RESERVE, movement, fx);
        reservations.apply(op, Action.COMMIT, movement, fx);
        long entry = jdbc.queryForObject("SELECT id FROM accounts_service.journal_entries WHERE operation_id = ?",
                Long.class, op);
        ledger.reverse(entry, "dispute");
        assertEquals(0, new BigDecimal("100.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("0.00").compareTo(balance(eur)));
        assertTrue(reconciliation.check().trialBalanceBreaks().isEmpty());
    }

    @Test
    void validationRefusalsLeaveNoReservationAndNoJournal() {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID();
        Movement movement = new Movement(OWNER, usd, eur, new BigDecimal("50.00"));
        var failure = assertThrows(ResponseStatusException.class, () -> reservations.apply(op, Action.RESERVE, movement,
                fx("47.00", "EUR", "0.92", UUID.randomUUID())));
        assertEquals("FX_RATE_MISMATCH", failure.getReason());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.movement_reservations WHERE operation_id = ?", Integer.class, op));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM accounts_service.journal_entries WHERE operation_id = ?", Integer.class, op));
    }

    @Test
    void theSignedGrpcRequestSettlesAndATamperedRateOrQuoteIsRefused() throws Exception {
        long usd = account("100.00", "USD"), eur = account("0.00", "EUR");
        UUID op = UUID.randomUUID(), quote = UUID.randomUUID();
        String fxPart = ":fx:USD:9.20:EUR:0.92000000:" + quote;

        assertEquals(Status.Code.OK, call(op, Action.RESERVE, usd, eur, "10.00", fxPart,
                request -> request.setDebitCurrency("USD").setCreditAmount("9.20").setCreditCurrency("EUR")
                        .setFxRate("0.92000000").setFxQuoteId(quote.toString())));
        // Signed for 0.92 but sent with another credit amount.
        assertEquals(Status.Code.PERMISSION_DENIED, call(UUID.randomUUID(), Action.RESERVE, usd, eur, "10.00", fxPart,
                request -> request.setDebitCurrency("USD").setCreditAmount("9.30").setCreditCurrency("EUR")
                        .setFxRate("0.93000000").setFxQuoteId(quote.toString())));
        // Signed without the FX part at all.
        assertEquals(Status.Code.PERMISSION_DENIED, call(UUID.randomUUID(), Action.RESERVE, usd, eur, "10.00", "",
                request -> request.setDebitCurrency("USD").setCreditAmount("9.20").setCreditCurrency("EUR")
                        .setFxRate("0.92000000").setFxQuoteId(quote.toString())));
        // Four of the five fields.
        assertEquals(Status.Code.INVALID_ARGUMENT, call(UUID.randomUUID(), Action.RESERVE, usd, eur, "10.00", fxPart,
                request -> request.setDebitCurrency("USD").setCreditAmount("9.20").setCreditCurrency("EUR")
                        .setFxRate("0.92000000")));
        assertEquals(Status.Code.OK, call(op, Action.COMMIT, usd, eur, "10.00", fxPart,
                request -> request.setDebitCurrency("USD").setCreditAmount("9.20").setCreditCurrency("EUR")
                        .setFxRate("0.92000000").setFxQuoteId(quote.toString())));
        assertEquals(0, new BigDecimal("90.00").compareTo(balance(usd)));
        assertEquals(0, new BigDecimal("9.20").compareTo(balance(eur)));

        // Rate and amounts that disagree are a precondition failure carrying the stable reason.
        UUID bad = UUID.randomUUID();
        String badFx = ":fx:USD:12.00:EUR:0.92000000:" + quote;
        var failure = callFailure(bad, Action.RESERVE, usd, eur, "10.00", badFx,
                request -> request.setDebitCurrency("USD").setCreditAmount("12.00").setCreditCurrency("EUR")
                        .setFxRate("0.92000000").setFxQuoteId(quote.toString()));
        assertEquals(Status.Code.FAILED_PRECONDITION, failure.getStatus().getCode());
        assertEquals("FX_RATE_MISMATCH", failure.getStatus().getDescription());
    }

    private interface Customize {
        void apply(MovementRequest.Builder request);
    }

    private Status.Code call(UUID operation, Action action, long from, long to, String amount, String fxPart,
                             Customize customize) throws Exception {
        StatusRuntimeException failure = callFailure(operation, action, from, to, amount, fxPart, customize);
        return failure == null ? Status.Code.OK : failure.getStatus().getCode();
    }

    private StatusRuntimeException callFailure(UUID operation, Action action, long from, long to, String amount,
                                               String fxPart, Customize customize) throws Exception {
        String canonical = "account-movement:v1:" + operation + ":" + action + ":" + OWNER + ":" + from + ":" + to
                + ":" + amount + fxPart;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var request = MovementRequest.newBuilder().setOperationId(operation.toString()).setAction(action.name())
                .setUserId(OWNER).setFromAccountId(from).setToAccountId(to).setAmount(amount);
        customize.apply(request);
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("x-movement-signature", Metadata.ASCII_STRING_MARSHALLER),
                HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))));
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", grpc.port()).usePlaintext().build();
        try {
            AccountLedgerGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)).applyMovement(request.build());
            return null;
        } catch (StatusRuntimeException failure) {
            return failure;
        } finally {
            channel.shutdownNow();
        }
    }

    private interface Script {
        void run(Connection connection) throws SQLException;
    }

    private SQLException commitFailure(Script script) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                script.run(connection);
                connection.commit();
                return null;
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException closed) {
                    // The pool may already have evicted the connection after a server error.
                }
                return failure;
            }
        }
    }

    private static long entry(Connection connection, String source) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO accounts_service.journal_entries (operation_id, source) VALUES (?, ?) RETURNING id
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, source);
            try (var rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static void line(Connection connection, long entry, int lineNo, String gl, Long customer, String side,
                             String currency, String amount) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO accounts_service.journal_lines (entry_id, line_no, gl_code, customer_account_id, side, currency, amount)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setLong(1, entry);
            statement.setInt(2, lineNo);
            statement.setString(3, gl);
            statement.setObject(4, customer);
            statement.setString(5, side);
            statement.setString(6, currency);
            statement.setBigDecimal(7, new BigDecimal(amount));
            statement.executeUpdate();
        }
    }
}
