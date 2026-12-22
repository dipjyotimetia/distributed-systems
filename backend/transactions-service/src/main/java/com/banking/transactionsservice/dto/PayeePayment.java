package com.banking.transactionsservice.dto;

import com.banking.transactionsservice.entity.Transaction.PaymentRail;

import java.math.BigDecimal;
import java.util.function.Supplier;

/**
 * A payment to a saved payee, resolved to where the money goes. {@code reference} is null when none was given.
 * {@code receiver} finds the other customer when the payee banks here and gives null otherwise. It is asked only for a
 * new payment, so a retry is answered from the record even if that account has closed since.
 */
public record PayeePayment(Long fromAccountId, BigDecimal amount, PaymentRail rail, String payeeName,
                           String destination, String merchantCategoryCode, String reference, Supplier<Receiver> receiver) {
    public record Receiver(long accountId, long userId, String payerName) {}
}
