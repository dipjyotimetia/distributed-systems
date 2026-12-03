package com.banking.transactionsservice.limits;

import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;

/** The customer's limit row stayed locked past the lock timeout. Nothing was recorded; retry later. */
public class LimitBusyException extends CodedProblemException {
    public static final String CODE = "LIMIT_CHECK_BUSY";

    public LimitBusyException(Throwable cause) {
        super(HttpStatus.SERVICE_UNAVAILABLE, CODE, "Another outbound movement for this customer is in progress; retry shortly", cause);
    }
}
