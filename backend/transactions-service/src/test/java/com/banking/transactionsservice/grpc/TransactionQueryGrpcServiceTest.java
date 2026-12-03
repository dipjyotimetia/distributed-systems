package com.banking.transactionsservice.grpc;

import com.banking.transactionsservice.entity.Transaction;
import com.banking.transactionsservice.security.JwtTokenUtil;
import com.banking.transactionsservice.service.TransactionService;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import transactions.v1.GetTransactionRequest;
import transactions.v1.TransactionView;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TransactionQueryGrpcServiceTest {
    private static final class Capture implements StreamObserver<TransactionView> {
        final List<TransactionView> values = new ArrayList<>();
        Throwable error;

        @Override public void onNext(TransactionView value) { values.add(value); }
        @Override public void onError(Throwable t) { error = t; }
        @Override public void onCompleted() { }
    }

    private static Capture query(Transaction transaction, String defaultCurrency) {
        var transactions = mock(TransactionService.class);
        var jwt = mock(JwtTokenUtil.class);
        when(jwt.validateToken("token")).thenReturn(true);
        when(jwt.getUserIdFromToken("token")).thenReturn(7L);
        when(transactions.getOwnedTransaction(5L, 7L)).thenReturn(transaction);
        when(transactions.defaultCurrency()).thenReturn(defaultCurrency);
        var metadata = new Metadata();
        metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer token");
        var capture = new Capture();
        Context.current().withValue(TransactionQueryGrpcServer.HEADERS, metadata).run(
                () -> new TransactionQueryGrpcService(transactions, jwt)
                        .getTransaction(GetTransactionRequest.newBuilder().setId(5).build(), capture));
        return capture;
    }

    private static Transaction completed(String amount, String sourceCurrency) {
        var transaction = new Transaction(7L, 1L, 2L, new BigDecimal(amount), Transaction.TransactionType.TRANSFER, "t");
        transaction.setId(5L);
        transaction.setStatus(Transaction.TransactionStatus.COMPLETED);
        transaction.setSourceCurrency(sourceCurrency);
        return transaction;
    }

    @Test
    void reportsTheAmountInMinorUnitsAndItsCurrency() {
        var capture = query(completed("12.34", "GBP"), "AUD");
        assertNull(capture.error);
        var view = capture.values.get(0);
        assertEquals(1234L, view.getAmountMinor());
        assertEquals("GBP", view.getCurrency());
        assertEquals("COMPLETED", view.getStatus());
    }

    @Test
    void usesTheConfiguredCurrencyWhenTheTransactionHasNone() {
        var view = query(completed("2.50", null), "AUD").values.get(0);
        assertEquals(250L, view.getAmountMinor());
        assertEquals("AUD", view.getCurrency());
    }

    @Test
    void leavesTheAmountUnsetRatherThanRounding() {
        var view = query(completed("1.005", "AUD"), "AUD").values.get(0);
        assertEquals(0L, view.getAmountMinor());
        assertEquals("", view.getCurrency());
    }
}
