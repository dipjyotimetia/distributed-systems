package com.banking.accountsservice.ledger;

import com.banking.accountsservice.contract.LedgerAdminApi;
import com.banking.accountsservice.contract.model.EodRun;
import com.banking.accountsservice.contract.model.LedgerDrift;
import com.banking.accountsservice.contract.model.LedgerReconciliationResult;
import com.banking.accountsservice.contract.model.LedgerRepairResult;
import com.banking.accountsservice.contract.model.TrialBalanceBreak;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Operational endpoints for the general ledger, generated from {@code contracts/openapi/accounts.yaml}
 * ({@code ledger-admin} tag). ROLE_ADMIN only.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class LedgerAdminController implements LedgerAdminApi {
    private final EodService eod;
    private final LedgerReconciliation reconciliation;
    private final LedgerRepair repair;

    public LedgerAdminController(EodService eod, LedgerReconciliation reconciliation, LedgerRepair repair) {
        this.eod = eod;
        this.reconciliation = reconciliation;
        this.repair = repair;
    }

    /**
     * Closes one business date, or every open business day up to today when {@code businessDate} is omitted.
     * Idempotent: a completed date is returned unchanged with {@code alreadyCompleted=true}.
     */
    @Override
    public ResponseEntity<List<EodRun>> closeBusinessDate(@Nullable LocalDate businessDate) {
        List<EodService.Run> runs = businessDate == null ? eod.closePending() : List.of(eod.closeBusinessDate(businessDate));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(runs.stream().map(LedgerAdminController::toContract).toList());
    }

    @Override
    public ResponseEntity<EodRun> getEodRun(LocalDate businessDate) {
        return eod.find(businessDate)
                .map(run -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(toContract(run)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @Override
    public ResponseEntity<LedgerReconciliationResult> reconcileLedger(Boolean full) {
        LedgerReconciliation.Result result = reconciliation.check(full == null || full);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(toContract(result));
    }

    /**
     * Posts GL_CONVERSION top-ups for accounts whose balance differs from their journal. Explicit admin
     * action only; idempotent.
     */
    @Override
    public ResponseEntity<List<LedgerRepairResult>> repairLedgerDrift() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(repair.repair().stream().map(LedgerAdminController::toContract).toList());
    }

    static EodRun toContract(EodService.Run run) {
        return new EodRun(run.businessDate(), EodRun.StatusEnum.fromValue(run.status()), run.accountsProcessed(),
                run.exceptions(), run.alreadyCompleted())
                .startedAt(run.startedAt())
                .completedAt(run.completedAt())
                .error(run.error());
    }

    static LedgerReconciliationResult toContract(LedgerReconciliation.Result result) {
        return new LedgerReconciliationResult(
                result.checkedAt().atOffset(ZoneOffset.UTC),
                result.accountsChecked(),
                result.driftCount(),
                result.drifts().stream().map(d -> new LedgerDrift(d.accountId(), d.currency(),
                        amount(d.balance()), amount(d.journalBalance()))).toList(),
                result.trialBalanceBreaks().stream().map(b -> new TrialBalanceBreak(b.currency(),
                        amount(b.debitsMinusCredits()))).toList(),
                result.consistent());
    }

    static LedgerRepairResult toContract(LedgerRepair.Repaired repaired) {
        return new LedgerRepairResult(repaired.accountId(), repaired.currency(), amount(repaired.balance()),
                amount(repaired.journalBalance()), amount(repaired.topUp()));
    }

    private static String amount(BigDecimal value) {
        return value.toPlainString();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ProblemDetail> invalid(IllegalArgumentException error) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(ProblemDetail.forStatusAndDetail(
                HttpStatus.UNPROCESSABLE_CONTENT, error.getMessage()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ProblemDetail> badDate() {
        return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_REQUEST, "businessDate must be an ISO date (yyyy-MM-dd)"));
    }

    @ExceptionHandler({EodService.RunInProgressException.class, EodService.TooEarlyException.class})
    ResponseEntity<ProblemDetail> inProgress(RuntimeException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT, error.getMessage()));
    }
}
