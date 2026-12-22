package com.banking.transactionsservice.dto;

import com.banking.transactionsservice.entity.Transaction.PaymentRail;

import java.math.BigDecimal;

/** A payment to a saved payee, resolved to where the money goes. {@code reference} is null when none was given. */
public record PayeePayment(Long fromAccountId, BigDecimal amount, PaymentRail rail, String payeeName,
                           String destination, String merchantCategoryCode, String reference) {}
