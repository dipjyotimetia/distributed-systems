package com.banking.transactionsservice.service;

import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/**
 * A rejection carrying a stable machine-readable {@code code}, rendered by
 * {@code GlobalExceptionHandler} as problem+json with {@code code} as an extension member.
 */
public class CodedProblemException extends ResponseStatusException {
    private final String code;

    public CodedProblemException(HttpStatusCode status, String code, String detail) {
        this(status, code, detail, null);
    }

    public CodedProblemException(HttpStatusCode status, String code, String detail, Throwable cause) {
        super(status, detail, cause);
        this.code = code;
        getBody().setProperty("code", code);
    }

    public String code() {
        return code;
    }
}
