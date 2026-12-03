package com.banking.transactionsservice.limits;

import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;

/**
 * Stable code {@code LIMIT_EXCEEDED}; the {@code limit} extension member names the limit
 * (PER_TRANSACTION, DAILY or VELOCITY). {@code LIMIT_CURRENCY_UNSUPPORTED} means the amount
 * could not be converted to the limit currency, so no limit could be evaluated (fail closed).
 */
public class LimitExceededException extends CodedProblemException {
    public static final String CODE = "LIMIT_EXCEEDED";
    public static final String CURRENCY_UNSUPPORTED = "LIMIT_CURRENCY_UNSUPPORTED";

    private final LimitType type;

    public LimitExceededException(LimitPolicy.Violation violation, String currency) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, CODE, message(violation));
        this.type = violation.type();
        var body = getBody();
        body.setProperty("limit", violation.type().name());
        body.setProperty("limitValue", violation.limit().toPlainString());
        body.setProperty("used", violation.used().toPlainString());
        body.setProperty("requested", violation.requested().toPlainString());
        body.setProperty("currency", currency);
    }

    private LimitExceededException(String detail) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, CURRENCY_UNSUPPORTED, detail);
        this.type = null;
    }

    public static LimitExceededException currencyUnsupported(String currency) {
        return new LimitExceededException("No rate to convert " + currency + " to the limit currency");
    }

    /** Null when the limit could not be evaluated for lack of a conversion rate. */
    public LimitType type() {
        return type;
    }

    /** Reason code usable as a movement rejection reason (at most 48 characters). */
    public String reasonCode() {
        return type == null ? CURRENCY_UNSUPPORTED : CODE + "_" + type.name();
    }

    private static String message(LimitPolicy.Violation violation) {
        return switch (violation.type()) {
            case PER_TRANSACTION -> "Amount exceeds the per-transaction limit";
            case DAILY -> "Amount exceeds the remaining daily outbound limit";
            case VELOCITY -> "Too many outbound transfers in the velocity window";
        };
    }
}
