package com.banking.accountsservice.grpc;

import com.banking.accountsservice.entity.Account;
import com.banking.accountsservice.security.JwtTokenUtil;
import com.banking.accountsservice.security.OpenBankingInternalTokens;
import com.banking.accountsservice.service.AccountService;
import com.banking.accountsservice.service.MovementReservations;
import com.banking.accountsservice.service.MovementReservations.Action;
import com.banking.accountsservice.service.MovementReservations.Fx;
import com.banking.accountsservice.service.MovementReservations.Movement;
import com.banking.accountsservice.service.MovementReservations.Narrative;
import io.grpc.Context;
import jakarta.annotation.PostConstruct;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import ledger.v1.AccountLedgerGrpc;
import ledger.v1.ExactMovementCommand;
import ledger.v1.ExactMovementOutcome;
import ledger.v1.MovementScope;
import ledger.v1.GetAccountRequest;
import ledger.v1.GetAccountResponse;
import ledger.v1.MovementRequest;
import ledger.v1.MovementResult;
import ledger.v1.ResolveAccountRequest;
import ledger.v1.ResolveAccountResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "ledger.grpc.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerGrpcService extends AccountLedgerGrpc.AccountLedgerImplBase {
    static final Metadata.Key<String> SIGNATURE = Metadata.Key.of("x-movement-signature", Metadata.ASCII_STRING_MARSHALLER);
    static final Context.Key<Metadata> HEADERS = Context.key("ledger-headers");

    private final MovementReservations reservations;
    private final AccountService accounts;
    private final JwtTokenUtil jwt;
    private final String secret;

    @Autowired(required = false)
    private OpenBankingInternalTokens internalTokens;

    // Movement signing keys are deliberately separate from the JWT key: a service
    // that can verify customer tokens must not be able to sign ledger movements.
    @Value("${movement.exact-internal-secret:${movement.secret}}")
    private String exactInternalSecret;

    @Value("${movement.exact-outbound-secret:${movement.secret}}")
    private String exactOutboundSecret;

    // mTLS identities limited to debit-only movements (source set, no destination). The movement HMAC key is
    // shared, so without this a card-service key holder could sign a credit to any account.
    private Set<String> debitOnlyClients = LedgerMtls.clientSet("cards-service");

    @Value("${ledger.grpc.tls.debit-only-clients:cards-service}")
    void setDebitOnlyClients(String csv) {
        this.debitOnlyClients = LedgerMtls.clientSet(csv);
    }

    public LedgerGrpcService(MovementReservations reservations, AccountService accounts, JwtTokenUtil jwt,
                             @Value("${movement.secret}") String secret) {
        requireStrong("MOVEMENT_SECRET (movement.secret)", secret);
        this.reservations = reservations;
        this.accounts = accounts;
        this.jwt = jwt;
        this.secret = secret;
    }

    /** HMAC-SHA256 keys shorter than this are refused at startup; there is no fallback. */
    static final int MIN_SECRET_BYTES = 32;

    static void requireStrong(String name, String value) {
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(name + " must be set to at least " + MIN_SECRET_BYTES
                    + " bytes for the ledger gRPC service");
        }
    }

    @PostConstruct
    void validateExactSecrets() {
        requireStrong("movement.exact-internal-secret", exactInternalSecret);
        requireStrong("movement.exact-outbound-secret", exactOutboundSecret);
    }

    @Override
    public void applyMovement(MovementRequest request, StreamObserver<MovementResult> response) {
        apply(request, response, "account-movement:v1:", false);
    }

    @Override
    public void applyOutboundAud(MovementRequest request, StreamObserver<MovementResult> response) {
        apply(request, response, "outbound-aud-movement:v1:", true);
    }

    @Override
    public void getAccount(GetAccountRequest request, StreamObserver<GetAccountResponse> response) {
        String authorization = header("authorization");
        Long userId = null;
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authorization.substring(7);
            if (jwt.validateToken(token)) {
                userId = jwt.getUserIdFromToken(token);
            } else if (internalTokens != null) {
                // openbanking-service ownership check: read-only token, GetAccount only.
                userId = internalTokens.verify(OpenBankingInternalTokens.GRPC, "/ledger.v1.AccountLedger/GetAccount", token)
                        .map(OpenBankingInternalTokens.Identity::userId).orElse(null);
            }
        }
        if (userId == null) {
            response.onError(Status.UNAUTHENTICATED.withDescription("Sign in to continue").asRuntimeException());
            return;
        }
        try {
            var account = accounts.getAccountById(request.getAccountId(), userId);
            response.onNext(GetAccountResponse.newBuilder()
                    .setAccountId(account.getId())
                    .setUserId(userId)
                    .setAccountNumber(account.getAccountNumber())
                    .build());
            response.onCompleted();
        } catch (RuntimeException notOwned) {
            response.onError(Status.NOT_FOUND.withDescription("Account not found").asRuntimeException());
        }
    }

    @Override
    public void resolveAccount(ResolveAccountRequest request, StreamObserver<ResolveAccountResponse> response) {
        if (!signed("account-resolve:v1:" + request.getBsb() + ":" + request.getAccountNumber(),
                header("x-movement-signature"), secret)) {
            response.onError(Status.PERMISSION_DENIED.asRuntimeException());
            return;
        }
        var found = accounts.resolve(request.getBsb(), request.getAccountNumber());
        if (found.isEmpty()) {
            response.onError(Status.NOT_FOUND.withDescription("Account not found").asRuntimeException());
            return;
        }
        var account = found.get();
        response.onNext(ResolveAccountResponse.newBuilder()
                .setAccountId(account.getId())
                .setUserId(account.getUserId())
                .setCurrency(account.getCurrency())
                .setActive(account.getStatus() == Account.Status.ACTIVE)
                .build());
        response.onCompleted();
    }

    @Override
    public void reserve(ExactMovementCommand command, StreamObserver<ExactMovementOutcome> response) {
        exact(command, response, Action.RESERVE, ExactMovementOutcome.Status.STATUS_RESERVED);
    }

    @Override
    public void post(ExactMovementCommand command, StreamObserver<ExactMovementOutcome> response) {
        exact(command, response, Action.COMMIT, ExactMovementOutcome.Status.STATUS_POSTED);
    }

    @Override
    public void release(ExactMovementCommand command, StreamObserver<ExactMovementOutcome> response) {
        exact(command, response, Action.COMPENSATE, ExactMovementOutcome.Status.STATUS_RELEASED);
    }

    private void exact(ExactMovementCommand command, StreamObserver<ExactMovementOutcome> response,
                       Action action, ExactMovementOutcome.Status outcome) {
        try {
            UUID operation = UUID.fromString(command.getOperationId());
            String currency = command.getCurrency();
            boolean outbound = command.getScope() == MovementScope.MOVEMENT_SCOPE_OUTBOUND;
            if ((!outbound && command.getScope() != MovementScope.MOVEMENT_SCOPE_INTERNAL)
                    || (outbound && (!"AUD".equals(currency) || !command.hasFromAccountId() || command.hasToAccountId()))
                    || !currency.matches("[A-Z]{3}")
                    || !command.getAmount().matches("(0|[1-9][0-9]{0,16})([.][0-9]{1,2})?")) {
                throw new IllegalArgumentException("Invalid exact movement");
            }
            Movement movement = new Movement(command.getUserId(),
                    command.hasFromAccountId() ? command.getFromAccountId() : null,
                    command.hasToAccountId() ? command.getToAccountId() : null, new BigDecimal(command.getAmount()));
            if (!shapeAllowed(movement, null)) {
                response.onError(debitOnlyDenied());
                return;
            }
            String scope = outbound ? "exact-outbound-movement:v1:" : "exact-internal-movement:v1:";
            if (!signed(scope + currency + ":", operation, action, movement,
                    header("x-movement-signature"), outbound ? exactOutboundSecret : exactInternalSecret)) {
                response.onError(Status.PERMISSION_DENIED.asRuntimeException());
                return;
            }
            reservations.applyExact(operation, action, movement, currency, outbound);
            response.onNext(ExactMovementOutcome.newBuilder().setStatus(outcome).build());
            response.onCompleted();
        } catch (ResponseStatusException failure) {
            response.onError(grpc(failure.getStatusCode()).withDescription(failure.getReason()).asRuntimeException());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("Invalid exact movement").asRuntimeException());
        }
    }

    private void apply(MovementRequest request, StreamObserver<MovementResult> response, String scope, boolean outbound) {
        try {
            UUID operation = UUID.fromString(request.getOperationId());
            Action action = Action.valueOf(request.getAction());
            Movement movement = new Movement(request.getUserId(),
                    request.hasFromAccountId() ? request.getFromAccountId() : null,
                    request.hasToAccountId() ? request.getToAccountId() : null,
                    new BigDecimal(request.getAmount()), request.hasToUserId() ? request.getToUserId() : null);
            Fx fx = fx(request);
            Narrative narrative = new Narrative(request.hasFromNarrative() ? request.getFromNarrative() : null,
                    request.hasToNarrative() ? request.getToNarrative() : null);
            if (outbound && (fx != null || movement.toUserId() != null || !narrative.equals(Narrative.NONE))) {
                throw new IllegalArgumentException("Outbound payments carry one account, one currency and no narrative");
            }
            if (!shapeAllowed(movement, fx)) {
                response.onError(debitOnlyDenied());
                return;
            }
            if (!signed(canonical(scope, operation, action, movement, fx, narrative),
                    header("x-movement-signature"), secret)) {
                response.onError(Status.PERMISSION_DENIED.asRuntimeException());
                return;
            }
            if (outbound) {
                reservations.applyOutbound(operation, action, movement);
            } else if (fx != null) {
                reservations.apply(operation, action, movement, fx, narrative);
            } else {
                reservations.apply(operation, action, movement, narrative);
            }
            response.onNext(MovementResult.getDefaultInstance());
            response.onCompleted();
        } catch (ResponseStatusException failure) {
            response.onError(grpc(failure.getStatusCode()).withDescription(failure.getReason()).asRuntimeException());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("Invalid movement").asRuntimeException());
        }
    }

    /**
     * Callers listed in {@code ledger.grpc.tls.debit-only-clients} (cards-service by default) may only take money
     * out of an account: a source account, no destination, single currency. Without mTLS there is no caller
     * identity and every signed movement is allowed, as before.
     */
    private boolean shapeAllowed(Movement movement, Fx fx) {
        if (!LedgerMtls.debitOnly(LedgerMtls.CLIENT_IDENTITIES.get(), debitOnlyClients)) {
            return true;
        }
        return movement.fromAccountId() != null && movement.toAccountId() == null && fx == null;
    }

    private static RuntimeException debitOnlyDenied() {
        return Status.PERMISSION_DENIED.withDescription("Caller may only debit an account").asRuntimeException();
    }

    /** All five cross-currency fields or none; anything else is an invalid request. */
    private static Fx fx(MovementRequest request) {
        int present = (request.hasDebitCurrency() ? 1 : 0) + (request.hasCreditAmount() ? 1 : 0)
                + (request.hasCreditCurrency() ? 1 : 0) + (request.hasFxRate() ? 1 : 0)
                + (request.hasFxQuoteId() ? 1 : 0);
        if (present == 0) {
            return null;
        }
        if (present != 5) {
            throw new IllegalArgumentException("Incomplete cross-currency movement");
        }
        return new Fx(request.getDebitCurrency(), new BigDecimal(request.getCreditAmount()),
                request.getCreditCurrency(), new BigDecimal(request.getFxRate()),
                UUID.fromString(request.getFxQuoteId()));
    }

    private boolean signed(String scope, UUID operation, Action action, Movement movement, String signature, String key) {
        return signed(canonical(scope, operation, action, movement, null, Narrative.NONE), signature, key);
    }

    private static boolean signed(String canonical, String signature, String key) {
        if (signature == null) {
            return false;
        }
        try {
            byte[] expected = mac(key, canonical);
            return MessageDigest.isEqual(expected, HexFormat.of().parseHex(signature));
        } catch (IllegalArgumentException | GeneralSecurityException invalid) {
            return false;
        }
    }

    /**
     * The string every ledger caller signs. Absent account ids render as {@code null}; amounts use
     * {@link BigDecimal#toPlainString()}. A cross-currency movement appends its credit leg (scales 2 and 8), a payment
     * to another customer appends that customer, and narratives are appended in Base64 so that their text cannot
     * imitate another field. Golden vectors: {@code LedgerSignatureVectorsTest}.
     */
    static String canonical(String scope, UUID operation, Action action, Movement movement, Fx fx, Narrative narrative) {
        String data = scope + operation + ":" + action + ":" + movement.userId()
                + ":" + movement.fromAccountId() + ":" + movement.toAccountId() + ":" + movement.amount().toPlainString();
        if (fx != null) {
            data += ":fx:" + fx.debitCurrency() + ":" + fx.creditAmount().toPlainString() + ":" + fx.creditCurrency()
                    + ":" + fx.rate().toPlainString() + ":" + fx.quoteId();
        }
        if (movement.toUserId() != null) {
            data += ":to-user:" + movement.toUserId();
        }
        if (!narrative.equals(Narrative.NONE)) {
            data += ":text:" + base64(narrative.from()) + ":" + base64(narrative.to());
        }
        return data;
    }

    private static String base64(String text) {
        return text == null ? "" : Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] mac(String key, String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String header(String name) {
        Metadata metadata = HEADERS.get();
        if (metadata == null) {
            return null;
        }
        return metadata.get(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER));
    }

    private static Status grpc(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> Status.INVALID_ARGUMENT;
            case 401 -> Status.UNAUTHENTICATED;
            case 403 -> Status.PERMISSION_DENIED;
            case 404 -> Status.NOT_FOUND;
            case 409 -> Status.ABORTED;
            case 422 -> Status.FAILED_PRECONDITION;
            default -> Status.INTERNAL;
        };
    }
}
