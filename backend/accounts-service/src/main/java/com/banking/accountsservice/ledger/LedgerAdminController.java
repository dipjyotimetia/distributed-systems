package com.banking.accountsservice.ledger;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.LocalDate;
import java.util.List;

/** Operational endpoints for the general ledger. ROLE_ADMIN only. */
@RestController
@RequestMapping("/api/v1/admin/ledger")
@PreAuthorize("hasRole('ADMIN')")
public class LedgerAdminController {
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
    @PostMapping("/eod/close")
    public ResponseEntity<List<EodService.Run>> close(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate businessDate) {
        List<EodService.Run> runs = businessDate == null ? eod.closePending() : List.of(eod.closeBusinessDate(businessDate));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs);
    }

    @GetMapping("/eod/runs/{businessDate}")
    public ResponseEntity<EodService.Run> run(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate businessDate) {
        return eod.find(businessDate).map(run -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(run))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/reconciliation")
    public ResponseEntity<LedgerReconciliation.Result> reconcile(@RequestParam(defaultValue = "true") boolean full) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reconciliation.check(full));
    }

    /**
     * Posts GL_CONVERSION top-ups for accounts whose balance differs from their journal. Explicit admin
     * action only; idempotent.
     */
    @PostMapping("/repair")
    public ResponseEntity<List<LedgerRepair.Repaired>> repairDrift() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(repair.repair());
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
