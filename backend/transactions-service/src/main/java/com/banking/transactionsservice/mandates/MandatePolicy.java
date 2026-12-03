package com.banking.transactionsservice.mandates;

import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** The deterministic rules of design.md 1.1 and 1.2, free of I/O so they are unit-testable. */
public final class MandatePolicy {
    public static final String NOT_FOUND = "MANDATE_NOT_FOUND";
    public static final String TAMPERED = "MANDATE_TAMPERED";
    public static final String EXPIRED = "MANDATE_EXPIRED";
    public static final String INACTIVE = "MANDATE_INACTIVE";
    public static final String PAYEE_NOT_ALLOWED = "MANDATE_PAYEE_NOT_ALLOWED";
    public static final String CURRENCY_MISMATCH = "MANDATE_CURRENCY_MISMATCH";
    public static final String AMOUNT_EXCEEDED = "MANDATE_AMOUNT_EXCEEDED";
    public static final String TOTAL_EXCEEDED = "MANDATE_TOTAL_EXCEEDED";
    public static final String USES_EXHAUSTED = "MANDATE_USES_EXHAUSTED";
    public static final String STEP_UP_REQUIRED = "MANDATE_STEP_UP_REQUIRED";
    public static final String CONFIRMATION_INVALID = "MANDATE_CONFIRMATION_INVALID";
    public static final String INVALID = "MANDATE_INVALID";

    private static final Pattern DECIMAL = Pattern.compile("\\d{1,15}(\\.\\d{1,4})?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private MandatePolicy() {}

    /** A refusal with the status and code the spec assigns it. */
    public record Refusal(HttpStatus status, String code, String detail) {}

    /** The payment as the policy sees it. {@code stepUpConfirmed} is the result of verifying the token, if one was sent. */
    public record Payment(long toAccountId, BigDecimal amount, String currency, boolean hasConfirmationToken,
                          boolean stepUpConfirmed) {}

    /**
     * The checks that need no stored usage: tamper, expiry, status, payee, currency, caps and step-up, in the
     * spec's order. Returns the first refusal, or empty when the payment may proceed. {@code signatureValid} is the
     * outcome of {@link MandateSigner#verify}. The caller persists the EXPIRED status when it sees
     * {@link #EXPIRED}.
     */
    public static Optional<Refusal> check(MandateRow mandate, boolean signatureValid, Payment payment, Instant now) {
        MandateTerms terms = mandate.terms();
        if (!signatureValid) {
            return refuse(HttpStatus.CONFLICT, TAMPERED, "The mandate's terms do not match their signature");
        }
        if (!now.isBefore(terms.validUntil())) {
            return refuse(HttpStatus.CONFLICT, EXPIRED, "The mandate has expired");
        }
        if (!MandateRow.ACTIVE.equals(mandate.status())) {
            return refuse(HttpStatus.CONFLICT, INACTIVE, "The mandate is " + mandate.status());
        }
        if (!terms.payeeAccountIds().contains(payment.toAccountId())) {
            return refuse(HttpStatus.UNPROCESSABLE_ENTITY, PAYEE_NOT_ALLOWED, "The payee is not covered by the mandate");
        }
        if (!terms.currency().trim().equals(payment.currency())) {
            return refuse(HttpStatus.UNPROCESSABLE_ENTITY, CURRENCY_MISMATCH,
                    "The mandate is in " + terms.currency().trim());
        }
        if (payment.amount().compareTo(terms.maxAmountPerPayment()) > 0) {
            return refuse(HttpStatus.UNPROCESSABLE_ENTITY, AMOUNT_EXCEEDED, "The amount exceeds the mandate's per-payment cap");
        }
        if (mandate.usedAmount().add(payment.amount()).compareTo(terms.maxTotalAmount()) > 0) {
            return refuse(HttpStatus.UNPROCESSABLE_ENTITY, TOTAL_EXCEEDED, "The amount exceeds what is left of the mandate");
        }
        if (mandate.usedCount() + 1 > terms.maxUses()) {
            return refuse(HttpStatus.CONFLICT, USES_EXHAUSTED, "The mandate has no uses left");
        }
        if (terms.stepUpThreshold() != null && payment.amount().compareTo(terms.stepUpThreshold()) > 0) {
            if (!payment.hasConfirmationToken()) {
                return refuse(HttpStatus.PRECONDITION_REQUIRED, STEP_UP_REQUIRED,
                        "The customer must confirm payments above " + terms.stepUpThreshold().toPlainString());
            }
            if (!payment.stepUpConfirmed()) {
                return refuse(HttpStatus.UNPROCESSABLE_ENTITY, CONFIRMATION_INVALID,
                        "The confirmation is invalid, expired, or for a different payment");
            }
        }
        return Optional.empty();
    }

    /** True when the amount above the step-up threshold needs a confirmation. */
    public static boolean needsStepUp(MandateTerms terms, BigDecimal amount) {
        return terms.stepUpThreshold() != null && amount.compareTo(terms.stepUpThreshold()) > 0;
    }

    /** True when this payment takes the mandate to a cap. */
    public static boolean reachesCap(MandateTerms terms, BigDecimal usedAmountAfter, int usedCountAfter) {
        return usedAmountAfter.compareTo(terms.maxTotalAmount()) >= 0 || usedCountAfter >= terms.maxUses();
    }

    /** A decimal string with at most 15 integer and 4 fraction digits, no sign and no exponent. */
    public static Optional<BigDecimal> parseDecimal(String text) {
        if (text == null || !DECIMAL.matcher(text).matches()) return Optional.empty();
        return Optional.of(new BigDecimal(text).setScale(4));
    }

    /** The first rule a new mandate breaks, or empty. Account ownership and currency are checked by the service. */
    public static Optional<String> validateNew(Long fromAccountId, List<Long> payees, String currency, String perPayment,
                                               String total, Integer maxUses, String stepUp, Instant validUntil,
                                               String purpose, Instant now) {
        if (fromAccountId == null || fromAccountId <= 0) return Optional.of("fromAccountId is required");
        if (payees == null || payees.isEmpty() || payees.size() > 20) {
            return Optional.of("payeeAccountIds must hold 1 to 20 accounts");
        }
        var seen = new HashSet<Long>();
        for (Long payee : payees) {
            if (payee == null || payee <= 0) return Optional.of("payeeAccountIds must be account ids");
            if (!seen.add(payee)) return Optional.of("payeeAccountIds must be distinct");
            if (payee.equals(fromAccountId)) return Optional.of("payeeAccountIds must not contain fromAccountId");
        }
        if (currency == null || !CURRENCY.matcher(currency).matches() || !isIso4217(currency)) {
            return Optional.of("currency must be an ISO 4217 code");
        }
        var cap = parseDecimal(perPayment);
        if (cap.isEmpty() || cap.get().signum() <= 0) return Optional.of("maxAmountPerPayment must be a decimal greater than 0");
        var sum = parseDecimal(total);
        if (sum.isEmpty() || sum.get().compareTo(cap.get()) < 0) {
            return Optional.of("maxTotalAmount must be a decimal of at least maxAmountPerPayment");
        }
        if (maxUses == null || maxUses < 1 || maxUses > 1000) return Optional.of("maxUses must be 1 to 1000");
        if (stepUp != null && parseDecimal(stepUp).isEmpty()) return Optional.of("stepUpThreshold must be a decimal of at least 0");
        if (validUntil == null || !validUntil.isAfter(now)) return Optional.of("validUntil must be in the future");
        if (validUntil.isAfter(now.plus(366, ChronoUnit.DAYS))) return Optional.of("validUntil must be at most 366 days ahead");
        if (purpose == null || purpose.isBlank() || purpose.length() > 200) return Optional.of("purpose must be 1 to 200 characters");
        return Optional.empty();
    }

    private static boolean isIso4217(String code) {
        try {
            java.util.Currency.getInstance(code);
            return true;
        } catch (IllegalArgumentException unknown) {
            return false;
        }
    }

    private static Optional<Refusal> refuse(HttpStatus status, String code, String detail) {
        return Optional.of(new Refusal(status, code, detail));
    }
}
