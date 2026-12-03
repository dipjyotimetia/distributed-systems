package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.FxApi;
import com.banking.transactionsservice.contract.model.FxQuote;
import com.banking.transactionsservice.contract.model.FxQuoteRequest;
import com.banking.transactionsservice.fx.FxQuoteService;
import com.banking.transactionsservice.fx.RateLock;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.CodedProblemException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.ZoneOffset;

@RestController
public class FxController implements FxApi {
    private final FxQuoteService quotes;

    public FxController(FxQuoteService quotes) {
        this.quotes = quotes;
    }

    @Override
    public ResponseEntity<FxQuote> createFxQuote(FxQuoteRequest request) {
        BigDecimal sourceAmount = request.getSourceAmount() == null ? null : amount(request.getSourceAmount());
        RateLock lock = quotes.quote(userId(), request.getSourceCurrency(), request.getTargetCurrency(), sourceAmount);
        var body = new FxQuote(lock.id(), lock.sourceCurrency(), lock.targetCurrency(), lock.rate().toPlainString(),
                lock.midRate().toPlainString(), lock.spreadBps().toPlainString(),
                lock.createdAt().atOffset(ZoneOffset.UTC), lock.expiresAt().atOffset(ZoneOffset.UTC));
        if (sourceAmount != null) {
            body.setTargetAmount(lock.convert(sourceAmount).toPlainString());
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    private static BigDecimal amount(String raw) {
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException invalid) {
            throw new CodedProblemException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Invalid sourceAmount");
        }
    }

    private static long userId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof UserAuthenticationDetails user) {
            return user.getUserId();
        }
        throw new CodedProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue");
    }
}
