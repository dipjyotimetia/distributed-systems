package com.banking.accountsservice.grpc;

import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Fx;
import com.banking.accountsservice.service.MovementReservations.Movement;
import com.banking.accountsservice.service.MovementReservations.Narrative;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Golden vectors for the ledger movement HMAC (x-movement-signature). Every caller (transactions-service,
 * cards-service, payments-worker) must produce these exact canonical strings and hex signatures; mirror the
 * table in the caller's own tests. The expected hex values were computed independently (Python hmac/sha256),
 * not by this code. No database or Spring context is needed.
 *
 * <p>Canonical string: {@code scope + operationId + ":" + action + ":" + userId + ":" + from + ":" + to + ":" + amount}
 * with absent account ids rendered as {@code null} and the amount at scale 2 (the server normalises "25" to
 * "25.00" before verifying, so callers must sign the scale-2 form). Cross-currency movements append
 * {@code ":fx:" + debitCurrency + ":" + creditAmount(scale 2) + ":" + creditCurrency + ":" + rate(scale 8) + ":" + quoteId}.
 * A payment to another customer appends {@code ":to-user:" + toUserId}, and narratives append
 * {@code ":text:" + base64(from) + ":" + base64(to)}, each empty when absent.
 * Exact movements use scope {@code exact-internal-movement:v1:<CCY>:} or {@code exact-outbound-movement:v1:<CCY>:}.
 */
class LedgerSignatureVectorsTest {
    static final String SECRET = "ledger-golden-vector-secret-0123456789";
    static final UUID OPERATION = UUID.fromString("3f2a1c4e-8b7d-4e6f-9a01-23456789abcd");
    static final UUID QUOTE = UUID.fromString("9b8c7d6e-5f40-4a3b-8c2d-1e0f9a8b7c6d");

    private static void vector(String scope, Action action, Movement movement, Fx fx, String canonical, String hex)
            throws Exception {
        vector(scope, action, movement, fx, Narrative.NONE, canonical, hex);
    }

    private static void vector(String scope, Action action, Movement movement, Fx fx, Narrative narrative,
                               String canonical, String hex) throws Exception {
        String data = LedgerGrpcService.canonical(scope, OPERATION, action, movement, fx, narrative);
        assertEquals(canonical, data);
        assertEquals(hex, HexFormat.of().formatHex(LedgerGrpcService.mac(SECRET, data)));
    }

    @Test
    void cardDebitWithoutDestination() throws Exception {
        vector("account-movement:v1:", Action.RESERVE, new Movement(42, 1001L, null, new BigDecimal("25")), null,
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:RESERVE:42:1001:null:25.00",
                "e8358c4656c273140e171e25ffabe3ed68155db9ed4d08520ebe08e7840f5e8e");
    }

    @Test
    void accountToAccountTransfer() throws Exception {
        vector("account-movement:v1:", Action.COMMIT, new Movement(42, 1001L, 1002L, new BigDecimal("1234.5")), null,
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:COMMIT:42:1001:1002:1234.50",
                "36f5abe9355859b8b18778cb683694f075de05091b4bff03ab8214146c160259");
    }

    @Test
    void creditWithoutSource() throws Exception {
        vector("account-movement:v1:", Action.COMPENSATE, new Movement(7, null, 2002L, new BigDecimal("0.01")), null,
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:COMPENSATE:7:null:2002:0.01",
                "ca584050699ad5b9d67f2726a0a2b1b6feb042df8ba56241c37a70db07deed41");
    }

    @Test
    void outboundAud() throws Exception {
        vector("outbound-aud-movement:v1:", Action.RESERVE, new Movement(42, 1001L, null, new BigDecimal("99.99")), null,
                "outbound-aud-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:RESERVE:42:1001:null:99.99",
                "0bf49a472af5bd11293d65757e5aaed1fd20146807ac29041d035bb3ae17e463");
    }

    @Test
    void crossCurrency() throws Exception {
        vector("account-movement:v1:", Action.RESERVE, new Movement(42, 1001L, 1002L, new BigDecimal("100")),
                new Fx("USD", new BigDecimal("151.23"), "AUD", new BigDecimal("1.5123"), QUOTE),
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:RESERVE:42:1001:1002:100.00"
                        + ":fx:USD:151.23:AUD:1.51230000:9b8c7d6e-5f40-4a3b-8c2d-1e0f9a8b7c6d",
                "44e85dc0a1c4f06eade411b083047af1d255eed42c8554d33ad20091e6a580b9");
    }

    @Test
    void exactInternal() throws Exception {
        vector("exact-internal-movement:v1:AUD:", Action.COMMIT, new Movement(42, 1001L, 1002L, new BigDecimal("10")),
                null, "exact-internal-movement:v1:AUD:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:COMMIT:42:1001:1002:10.00",
                "cc6cfa8179539f2add4680235cb595f4ae9b066d6abff704ff53c6abf8f480be");
    }

    @Test
    void paymentToAnotherCustomerWithNarratives() throws Exception {
        vector("account-movement:v1:", Action.RESERVE, new Movement(42, 1001L, 2002L, new BigDecimal("25"), 77L), null,
                new Narrative("Payment to Sam Lee: Rent", "Payment from Zoë Chan: Rent"),
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:RESERVE:42:1001:2002:25.00:to-user:77:text:"
                        + "UGF5bWVudCB0byBTYW0gTGVlOiBSZW50:UGF5bWVudCBmcm9tIFpvw6sgQ2hhbjogUmVudA==",
                "1a23a8796e4e0a9693eb38ed33b110d75dc14dc6683fa9049893f4b63db83fcc");
    }

    @Test
    void oneSidedNarrative() throws Exception {
        vector("account-movement:v1:", Action.RESERVE, new Movement(42, 1001L, null, new BigDecimal("25")), null,
                new Narrative("Cash out", null),
                "account-movement:v1:3f2a1c4e-8b7d-4e6f-9a01-23456789abcd:RESERVE:42:1001:null:25.00:text:Q2FzaCBvdXQ=:",
                "11b11caf5fb179f12604dabca3e0031bfc233b69447d6899fb1e91f2fc9aed6e");
    }
}
