package com.banking.transactionsservice.client;

import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import jakarta.servlet.http.HttpServletRequest;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.ExactMovementCommand;
import ledger.v1.ExactMovementOutcome;
import ledger.v1.MovementScope;
import ledger.v1.GetAccountRequest;
import ledger.v1.MovementRequest;
import ledger.v1.ResolveAccountRequest;
import com.banking.transactionsservice.service.CodedProblemException;
import com.banking.transactionsservice.service.CrossCurrencyUnsupportedException;
import com.banking.transactionsservice.service.InsufficientFundsException;
import com.banking.transactionsservice.service.MovementCoordinator.Action;
import com.banking.transactionsservice.service.MovementCoordinator.Fx;
import com.banking.transactionsservice.service.MovementCoordinator.Movement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class AccountsServiceClient {

    private static final Logger logger = LoggerFactory.getLogger(AccountsServiceClient.class);
    private static final Metadata.Key<String> SIGNATURE = Metadata.Key.of("x-movement-signature", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    // Ledger movement signing is keyed separately from JWT verification.
    @Value("${movement.secret}")
    private String movementSecret;

    @Value("${movement.exact-internal-secret:${movement.secret}}")
    private String exactMovementSecret;

    private final AccountLedgerGrpc.AccountLedgerBlockingStub ledger;

    public AccountsServiceClient(AccountLedgerGrpc.AccountLedgerBlockingStub ledger) {
        this.ledger = ledger;
    }

    public void applyMovement(UUID operation, Action action, Movement movement) {
        applyMovement(operation, action, movement, null);
    }

    /**
     * Same-currency movement when {@code fx} is null; otherwise a cross-currency one: the debit leg is
     * {@code movement.amount()} in the source currency and {@code fx} carries the credit leg, the applied rate
     * and the quote. The HMAC covers the credit leg, rate and quote.
     */
    public void applyMovement(UUID operation, Action action, Movement movement, Fx fx) {
        Metadata headers = new Metadata();
        headers.put(SIGNATURE, sign("account-movement:v1:", operation, action, movement, fx, movementSecret));
        MovementRequest.Builder request = MovementRequest.newBuilder()
                .setOperationId(operation.toString())
                .setAction(action.name())
                .setUserId(movement.userId())
                .setAmount(movement.amount().toPlainString());
        if (movement.fromAccountId() != null) {
            request.setFromAccountId(movement.fromAccountId());
        }
        if (movement.toAccountId() != null) {
            request.setToAccountId(movement.toAccountId());
        }
        if (movement.toUserId() != null) {
            request.setToUserId(movement.toUserId());
        }
        if (movement.fromNarrative() != null) {
            request.setFromNarrative(movement.fromNarrative());
        }
        if (movement.toNarrative() != null) {
            request.setToNarrative(movement.toNarrative());
        }
        if (fx != null) {
            request.setDebitCurrency(fx.debitCurrency())
                    .setCreditAmount(creditAmount(fx))
                    .setCreditCurrency(fx.creditCurrency())
                    .setFxRate(rate(fx))
                    .setFxQuoteId(fx.quoteId().toString());
        }
        try {
            ledger.withDeadlineAfter(4, TimeUnit.SECONDS).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)).applyMovement(request.build());
        } catch (StatusRuntimeException e) {
            if (action == Action.RESERVE && e.getStatus().getCode() == Status.Code.FAILED_PRECONDITION) {
                String reason = e.getStatus().getDescription();
                if ("CURRENCY_MISMATCH".equals(reason)) {
                    if (fx != null) {
                        throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_QUOTE_CURRENCY_MISMATCH",
                                "The quote's currencies do not match the accounts' currencies", e);
                    }
                    // No quote: the ledger will not move money between two currencies at par.
                    throw new CrossCurrencyUnsupportedException();
                }
                if (fx != null && "FX_SCALE".equals(reason)) {
                    throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_PRECISION",
                            "An amount has more decimals than its currency allows", e);
                }
                if (fx != null && "FX_RATE_MISMATCH".equals(reason)) {
                    // The ledger recomputed amount * rate (rounded down) and got a different credit than the quote.
                    throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_RATE_MISMATCH",
                            "The converted amount does not match the quoted rate", e);
                }
                if (fx != null && "FX_AMOUNT_TOO_SMALL".equals(reason)) {
                    throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "FX_AMOUNT_TOO_SMALL",
                            "The amount converts to less than the smallest unit of the destination currency", e);
                }
                throw new InsufficientFundsException("Insufficient balance for movement");
            }
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Account movement rejected");
            }
            if (e.getStatus().getCode() == Status.Code.ABORTED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Account movement rejected");
            }
            if (e.getStatus().getCode() == Status.Code.INVALID_ARGUMENT) {
                throw new CodedProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "MOVEMENT_INVALID",
                        "The ledger rejected the movement as malformed", e);
            }
            if (e.getStatus().getCode() == Status.Code.PERMISSION_DENIED) {
                // Our signature was refused: a deployment problem (mismatched MOVEMENT_SECRET), not the caller's.
                logger.error("Ledger refused the movement signature for operation {}", operation);
                throw new CodedProblemException(HttpStatus.BAD_GATEWAY, "LEDGER_REFUSED_REQUEST",
                        "The ledger refused this service's request", e);
            }
            throw e;
        }
    }

    public void applyExact(UUID operation, Action action, Movement movement, String currency) {
        Metadata headers = new Metadata();
        headers.put(SIGNATURE, sign("exact-internal-movement:v1:" + currency + ":", operation, action, movement, exactMovementSecret));
        var request = ExactMovementCommand.newBuilder().setOperationId(operation.toString())
                .setUserId(movement.userId()).setAmount(movement.amount().toPlainString())
                .setCurrency(currency).setScope(MovementScope.MOVEMENT_SCOPE_INTERNAL);
        if (movement.fromAccountId() != null) request.setFromAccountId(movement.fromAccountId());
        if (movement.toAccountId() != null) request.setToAccountId(movement.toAccountId());
        var client = ledger.withDeadlineAfter(4, TimeUnit.SECONDS).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
        var command = request.build();
        var result = switch (action) {
            case RESERVE -> client.reserve(command);
            case COMMIT -> client.post(command);
            case COMPENSATE -> client.release(command);
        };
        var expected = switch (action) {
            case RESERVE -> ExactMovementOutcome.Status.STATUS_RESERVED;
            case COMMIT -> ExactMovementOutcome.Status.STATUS_POSTED;
            case COMPENSATE -> ExactMovementOutcome.Status.STATUS_RELEASED;
        };
        if (result.getStatus() != expected) throw new IllegalStateException("Unexpected ledger outcome");
    }

    /** An account at this bank, whoever owns it. {@code active} is false when it cannot receive money now. */
    public record Destination(long accountId, long userId, String currency, boolean active) {}

    /** Empty when no open account has this BSB and number. */
    public Optional<Destination> resolve(String bsb, String accountNumber) {
        Metadata headers = new Metadata();
        headers.put(SIGNATURE, hmac("account-resolve:v1:" + bsb + ":" + accountNumber, movementSecret));
        try {
            var found = ledger.withDeadlineAfter(4, TimeUnit.SECONDS)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .resolveAccount(ResolveAccountRequest.newBuilder().setBsb(bsb).setAccountNumber(accountNumber).build());
            return Optional.of(new Destination(found.getAccountId(), found.getUserId(), found.getCurrency(), found.getActive()));
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            logger.error("Account lookup failed: {}", e.getStatus().getCode());
            throw new CodedProblemException(HttpStatus.SERVICE_UNAVAILABLE, "ACCOUNT_LOOKUP_UNAVAILABLE",
                    "We can't check that account right now. Please try again shortly", e);
        }
    }

    public boolean validateAccountOwnership(Long accountId, HttpServletRequest request) {
        try {
            Metadata headers = new Metadata();
            headers.put(AUTHORIZATION, request.getHeader("Authorization"));
            ledger.withDeadlineAfter(4, TimeUnit.SECONDS).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .getAccount(GetAccountRequest.newBuilder().setAccountId(accountId).build());
            return true;
        } catch (StatusRuntimeException e) {
            logger.error("Error validating account ownership for account {}: {}", accountId, e.getMessage());
            return false;
        }
    }

    private static String creditAmount(Fx fx) {
        return fx.creditAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    private static String rate(Fx fx) {
        return fx.rate().setScale(8, RoundingMode.UNNECESSARY).toPlainString();
    }

    private String sign(String scope, UUID operation, Action action, Movement movement, String key) {
        return sign(scope, operation, action, movement, null, key);
    }

    private String sign(String scope, UUID operation, Action action, Movement movement, Fx fx, String key) {
        String data = scope + operation + ":" + action + ":" + movement.userId()
                + ":" + movement.fromAccountId() + ":" + movement.toAccountId() + ":" + movement.amount().toPlainString();
        if (fx != null) {
            data += ":fx:" + fx.debitCurrency() + ":" + creditAmount(fx) + ":" + fx.creditCurrency()
                    + ":" + rate(fx) + ":" + fx.quoteId();
        }
        if (movement.toUserId() != null) {
            data += ":to-user:" + movement.toUserId();
        }
        if (movement.fromNarrative() != null || movement.toNarrative() != null) {
            data += ":text:" + base64(movement.fromNarrative()) + ":" + base64(movement.toNarrative());
        }
        return hmac(data, key);
    }

    private static String base64(String text) {
        return text == null ? "" : Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String hmac(String data, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign movement request", e);
        }
    }
}
