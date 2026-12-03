package com.banking.transactionsservice.controller;

import com.banking.transactionsservice.contract.AgentMandatesApi;
import com.banking.transactionsservice.contract.ContractJson;
import com.banking.transactionsservice.contract.model.AgentPaymentRequest;
import com.banking.transactionsservice.contract.model.Mandate;
import com.banking.transactionsservice.contract.model.MandateConfirmation;
import com.banking.transactionsservice.contract.model.MandateConfirmationRequest;
import com.banking.transactionsservice.contract.model.MandateCreateRequest;
import com.banking.transactionsservice.contract.model.MandatePayment;
import com.banking.transactionsservice.contract.model.TransactionResponse;
import com.banking.transactionsservice.mandates.MandateRepository.PaymentRow;
import com.banking.transactionsservice.mandates.MandateRow;
import com.banking.transactionsservice.mandates.MandateService;
import com.banking.transactionsservice.mandates.MandateTerms;
import com.banking.transactionsservice.security.UserAuthenticationDetails;
import com.banking.transactionsservice.service.CodedProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Mandate-bound agent payments. See docs/specs/ai-agents/design.md section 1. */
@RestController
public class AgentMandatesController implements AgentMandatesApi {
    private final MandateService mandates;
    private final ContractJson contractJson;

    public AgentMandatesController(MandateService mandates, ContractJson contractJson) {
        this.mandates = mandates;
        this.contractJson = contractJson;
    }

    @Override
    public ResponseEntity<Mandate> createMandate(MandateCreateRequest request) {
        var created = mandates.create(userId(), request, currentRequest());
        return ResponseEntity.status(HttpStatus.CREATED).body(toContract(created));
    }

    @Override
    public ResponseEntity<List<Mandate>> listMandates() {
        return ResponseEntity.ok(mandates.list(userId()).stream().map(AgentMandatesController::toContract).toList());
    }

    @Override
    public ResponseEntity<Mandate> getMandate(UUID mandateId) {
        return ResponseEntity.ok(toContract(mandates.get(userId(), mandateId)));
    }

    @Override
    public ResponseEntity<Mandate> revokeMandate(UUID mandateId) {
        return ResponseEntity.ok(toContract(mandates.revoke(userId(), mandateId)));
    }

    @Override
    public ResponseEntity<MandateConfirmation> createMandateConfirmation(UUID mandateId, MandateConfirmationRequest request) {
        var confirmation = mandates.confirm(userId(), mandateId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(new MandateConfirmation(confirmation.token(), utc(confirmation.expiresAt())));
    }

    @Override
    public ResponseEntity<TransactionResponse> createAgentPayment(UUID mandateId, String idempotencyKey, AgentPaymentRequest request) {
        var outcome = mandates.pay(userId(), mandateId, request, idempotencyKey, currentRequest());
        var body = contractJson.convert(outcome.transaction(), TransactionResponse.class);
        return ResponseEntity.status(outcome.replay() ? HttpStatus.OK : HttpStatus.CREATED).body(body);
    }

    @Override
    public ResponseEntity<List<MandatePayment>> listMandatePayments(UUID mandateId) {
        List<PaymentRow> rows = mandates.payments(userId(), mandateId);
        return ResponseEntity.ok(rows.stream().map(row -> new MandatePayment(row.transactionId(), row.toAccountId(),
                money(row.amount()), row.agentRunId(), utc(row.createdAt()))).toList());
    }

    static Mandate toContract(MandateRow row) {
        MandateTerms terms = row.terms();
        Instant now = Clock.systemUTC().instant();
        var mandate = new Mandate(terms.id(), terms.fromAccountId(), terms.payeeAccountIds(), terms.currency().trim(),
                money(terms.maxAmountPerPayment()), money(terms.maxTotalAmount()), terms.maxUses(), utc(terms.validUntil()),
                row.purpose(), Mandate.StatusEnum.valueOf(row.effectiveStatus(now)), money(row.usedAmount()), row.usedCount(),
                money(row.remainingAmount()), utc(row.createdAt()));
        mandate.setStepUpThreshold(terms.stepUpThreshold() == null ? null : money(terms.stepUpThreshold()));
        mandate.setRevokedAt(row.revokedAt() == null ? null : utc(row.revokedAt()));
        return mandate;
    }

    /** Plain decimal text with at least two and at most four fraction digits. */
    static String money(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return value.setScale(Math.max(2, Math.min(4, stripped.scale()))).toPlainString();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static long userId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getDetails() instanceof UserAuthenticationDetails user) {
            return user.getUserId();
        }
        throw new CodedProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue");
    }

    private static HttpServletRequest currentRequest() {
        return ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
    }
}
