package com.banking.payments;

import com.banking.payments.contract.ContractJson;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentsListTest {
    private static final String SECRET = "synthetic-payments-smoke-test-key-123456789";

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void listsOnlyTheAuthenticatedCustomer() {
        PaymentStore store = mock(PaymentStore.class);
        UUID id = UUID.fromString("597a4c24-019f-4ed6-884f-bf7cf8486f65");
        var owned = new PaymentStore.Payment(id, new PaymentStore.Instruction(10, "DEST00000001", 25),
                "PENDING", null, OffsetDateTime.parse("2026-11-21T00:00:00Z"), null, null);
        when(store.listOwned(71)).thenReturn(List.of(owned));
        when(store.listOwned(72)).thenReturn(List.of());
        var controller = new PaymentsController(store, mock(JdbcTemplate.class), new ContractJson(), SECRET, "");

        asCustomer(71);
        var first = controller.listPayments().getBody();
        asCustomer(72);
        var second = controller.listPayments().getBody();

        assertEquals(List.of(id), first.stream().map(payment -> payment.getId()).toList());
        assertEquals(List.of(), second);
        verify(store).listOwned(71);
        verify(store).listOwned(72);
    }

    @Test
    void omitsAnUnsetMerchantCategoryFromThePaymentResponse() {
        PaymentStore store = mock(PaymentStore.class);
        UUID unset = UUID.fromString("597a4c24-019f-4ed6-884f-bf7cf8486f65");
        UUID given = UUID.fromString("6ebeca05-61f1-4cae-bdd1-bade0e5beccd");
        // The column stores an omitted category as '', which reads back as no category.
        when(store.findOwned(71, unset)).thenReturn(new PaymentStore.Payment(unset,
                new PaymentStore.Instruction(10, "DEST00000001", 25, "", "", ""), "PENDING", null,
                OffsetDateTime.parse("2026-11-21T00:00:00Z"), null, null));
        when(store.findOwned(71, given)).thenReturn(new PaymentStore.Payment(given,
                new PaymentStore.Instruction(10, "DEST00000001", 25, "5411", "", ""), "PENDING", null,
                OffsetDateTime.parse("2026-11-21T00:00:00Z"), null, null));
        var controller = new PaymentsController(store, mock(JdbcTemplate.class), new ContractJson(), SECRET, "");

        asCustomer(71);
        assertNull(controller.getPayment(unset).getBody().getInstruction().getMerchantCategory());
        assertEquals("5411", controller.getPayment(given).getBody().getInstruction().getMerchantCategory());
        assertNull(new PaymentStore.Instruction(10, "DEST00000001", 25).merchantCategory());
    }

    private static void asCustomer(long id) {
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token(id));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static String token(long id) {
        return Jwts.builder().claim("userId", id).expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), Jwts.SIG.HS256).compact();
    }
}
