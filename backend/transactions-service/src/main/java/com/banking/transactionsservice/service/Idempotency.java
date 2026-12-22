package com.banking.transactionsservice.service;

import com.banking.transactionsservice.entity.Transaction;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

final class Idempotency {
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private Idempotency() {}

    static String key(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String header = request.getHeader("Idempotency-Key");
        if (header == null || header.isBlank()) {
            return null;
        }
        String key = header.trim();
        if (!KEY.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Idempotency-Key");
        }
        return key;
    }

    /** The key, or null when there is none and none is {@code required}. */
    static String required(HttpServletRequest request, boolean required) {
        String key = key(request);
        if (key == null && required && request != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required");
        }
        return key;
    }

    static String fingerprint(Transaction transaction) {
        String material = transaction.getType()
                + "|" + transaction.getFromAccountId()
                + "|" + transaction.getToAccountId()
                + "|" + transaction.getAmount().setScale(2, RoundingMode.HALF_UP).toPlainString()
                + "|" + (transaction.getDescription() == null ? "" : transaction.getDescription())
                // Appended only for FX transfers so existing fingerprints are unchanged.
                // Category, merchant category and counterparty are not included: a retry keeps the first assignment.
                + (transaction.getFxQuoteId() == null ? "" : "|fx:" + transaction.getFxQuoteId())
                // Appended only for payments to a payee, for the same reason: the same key and amount to a
                // different destination is a different payment.
                + (transaction.getPaymentRail() == null ? ""
                        : "|pay:" + transaction.getPaymentRail() + ":" + transaction.getPayeeDestination());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
